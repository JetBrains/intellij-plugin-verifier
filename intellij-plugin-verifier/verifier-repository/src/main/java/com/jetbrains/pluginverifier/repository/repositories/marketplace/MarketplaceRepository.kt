/*
 * Copyright 2000-2020 JetBrains s.r.o. and other contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package com.jetbrains.pluginverifier.repository.repositories.marketplace

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.LoadingCache
import com.jetbrains.plugin.structure.intellij.version.IdeVersion
import com.jetbrains.pluginverifier.repository.PluginRepository
import com.jetbrains.pluginverifier.repository.repositories.tracing.withLogging
import org.jetbrains.intellij.pluginRepository.PluginRepositoryException
import org.jetbrains.intellij.pluginRepository.PluginRepositoryFactory
import org.jetbrains.intellij.pluginRepository.model.*
import java.net.MalformedURLException
import java.net.URL
import java.text.MessageFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class MarketplaceRepository internal constructor(
  val repositoryURL: URL,
  private val waitBetweenPages: () -> Unit
) : PluginRepository {

  @JvmOverloads
  constructor(repositoryURL: URL = DEFAULT_URL) :
    this(repositoryURL, { Thread.sleep(COMPATIBLE_PLUGINS_PAGE_FETCH_DELAY_MS) })

  private val pluginRepositoryInstance =
    PluginRepositoryFactory.create(host = repositoryURL.toExternalForm()).withLogging()

  //This mapping never changes. Updates in JetBrains Marketplace have constant plugin ID.
  private val updateIdToPluginIdMapping = ConcurrentHashMap<Int, Int>()

  private val metadataCache: LoadingCache<MarketplaceUpdate, Optional<UpdateInfo>> = Caffeine.newBuilder()
    .expireAfterWrite(5, TimeUnit.MINUTES)
    .build {
      //Loading is required => this key is outdated => will request in batch and put to the cache.
      Optional.empty()
    }

  private val unavailablePluginIdentifiers = Caffeine.newBuilder()
    .build<String, Boolean>()

  private data class ModuleAndVersion(val id: String, val ideVersion: String?)
  private data class PluginAndVersion(val id: StringPluginId, val ideVersion: String?)

  private val pluginMetadataCache = Caffeine.newBuilder()
    .maximumSize(512)
    .expireAfterAccess(5, TimeUnit.MINUTES)
    .build<PluginAndVersion, List<MarketplaceUpdate>>()

  private val modulesForPluginCache = Caffeine.newBuilder()
    .maximumSize(512)
    .expireAfterAccess(5, TimeUnit.MINUTES)
    .build<ModuleAndVersion, List<UpdateBean>>()

  private val ideVersionInterner = IdeVersionInterner()

  override fun getLastCompatiblePlugins(ideVersion: IdeVersion): List<UpdateInfo> =
    getLastCompatiblePlugins(ideVersion, onIncompleteCoverage = null)

  /**
   * With [onIncompleteCoverage], returns updates for the IDs already fetched when Marketplace rejects
   * the page at offset 10000 with its known max validation error. Reports the number of IDs after the updates are loaded.
   */
  fun getLastCompatiblePlugins(ideVersion: IdeVersion, onIncompleteCoverage: ((Int) -> Unit)?): List<UpdateInfo> {
    val pluginManager = pluginRepositoryInstance.pluginManager
    val (pluginsXmlIds, incompleteCoverage) = getCompatiblePluginsXmlIds(ideVersion, allowIncompleteCoverage = onIncompleteCoverage != null)
    val updates = pluginManager.searchCompatibleUpdates(pluginsXmlIds, ideVersion.asString(), channel = "")
    val pluginIdAndUpdateIds = updates.map { it.pluginId to it.id }
    return getPluginInfosForManyPluginIdsAndUpdateIds(pluginIdAndUpdateIds).values.toList().also {
      if (incompleteCoverage) onIncompleteCoverage?.invoke(pluginsXmlIds.size)
    }
  }

  private fun getCompatiblePluginsXmlIds(ideVersion: IdeVersion, allowIncompleteCoverage: Boolean): Pair<List<String>, Boolean> {
    val pluginManager = pluginRepositoryInstance.pluginManager
    val ids = mutableListOf<String>()
    var offset = 0

    while (true) {
      val batch = try {
        @Suppress("DEPRECATION")
        pluginManager.getCompatiblePluginsXmlIds(ideVersion.asString(), COMPATIBLE_PLUGINS_PAGE_SIZE, offset)
      } catch (e: PluginRepositoryException) {
        if (allowIncompleteCoverage && offset == COMPATIBLE_PLUGINS_REJECTED_OFFSET &&
          COMPATIBLE_PLUGINS_PAGE_SIZE == 1000 && isCompatiblePluginsPageLimitError(e)) {
          return ids to true
        }
        throw e
      }
      ids.addAll(batch)
      offset += batch.size

      if (batch.size < COMPATIBLE_PLUGINS_PAGE_SIZE) break
      waitBetweenPages()
    }

    return ids to false
  }

  private fun isCompatiblePluginsPageLimitError(exception: PluginRepositoryException): Boolean {
    val message = exception.message ?: return false
    // The REST client appends the actual HTTP status after the response body and reason phrase.
    if (message.substringAfterLast('\n') != MessageFormat.format("Request failed. Status code {0}.", 400)) return false

    val response = message.trimStart()
    if (response.substringBefore('\n').trimEnd() == COMPATIBLE_PLUGINS_MAX_ERROR) return true
    if (!response.startsWith('{')) return false
    return try {
      // The first JSON value is the response body. The client adds its own text after it.
      errorBodyMapper.readTree(response)?.get("message")?.textValue() == COMPATIBLE_PLUGINS_MAX_ERROR
    } catch (_: JsonProcessingException) {
      false
    }
  }

  override fun getLastCompatibleVersionOfPlugin(ideVersion: IdeVersion, pluginId: String): UpdateInfo? {
    val pluginAndVersion = PluginAndVersion(pluginId, ideVersion.intern())
    val compatibleUpdates: List<MarketplaceUpdate> = pluginMetadataCache.get(pluginAndVersion) {
      pluginRepositoryInstance.pluginManager
        .searchCompatibleUpdates(listOf(pluginId), ideVersion.asString())
        .map { MarketplaceUpdate(it.pluginId, it.id) }
    }
    return compatibleUpdates
      .firstOrNull()
      ?.let { getOrRequestInfo(it) }
  }

  override fun getAllVersionsOfPlugin(pluginId: String): List<UpdateInfo> {
    if (unavailablePluginIdentifiers.getIfPresent(pluginId) != null) return emptyList()
    val pluginBean = getPluginByXmlId(pluginId)
    if (pluginBean == null) {
      unavailablePluginIdentifiers.put(pluginId, true)
      return emptyList()
    } else {
      val pluginVersions = pluginRepositoryInstance.pluginManager.getPluginVersions(pluginBean.id)
      val pluginIdAndUpdateIds = pluginVersions.map { pluginBean.id to it.id }
      return getPluginInfosForManyPluginIdsAndUpdateIds(pluginIdAndUpdateIds).values.toList()
    }
  }

  private fun getPluginByXmlId(pluginId: String): PluginBean? {
    return try {
      pluginRepositoryInstance.pluginManager.getPluginByXmlId(pluginId)
    } catch (e: PluginRepositoryException) {
      if (e.message?.contains("\"statusCode\":403") == true) {
        null
      } else {
        throw e
      }
    }
  }

  override fun getPluginsDeclaringModule(moduleId: String, ideVersion: IdeVersion?): List<UpdateInfo> {
    val moduleAndVersion = ModuleAndVersion(moduleId, ideVersion.intern())

    val plugins = modulesForPluginCache.get(moduleAndVersion) {
      pluginRepositoryInstance.pluginManager.searchCompatibleUpdates(
        module = moduleId, build = ideVersion?.asString().orEmpty()
      )
    }
    if (plugins.isEmpty()) {
      return emptyList()
    }
    val pluginIdAndUpdateIds = plugins.map { it.pluginId to it.id }
    return getPluginInfosForManyPluginIdsAndUpdateIds(pluginIdAndUpdateIds).values.toList()
  }

  private fun createAndCacheUpdateInfo(metadata: IntellijUpdateMetadata, pluginId: Int): UpdateInfo {
    val updateInfo = UpdateInfo(
      metadata.xmlId,
      metadata.name,
      metadata.version,
      metadata.since.prepareIdeVersion(),
      metadata.until.prepareIdeVersion(),
      metadata.vendor,
      parseSourceCodeUrl(metadata.sourceCodeUrl),
      getDownloadUrl(metadata.id),
      metadata.id,
      getBrowserUrl(pluginId),
      metadata.tags,
      pluginId
    )
    updateIdToPluginIdMapping[updateInfo.updateId] = pluginId
    metadataCache.put(updateInfo.toMarketplaceUpdate(), Optional.of(updateInfo))
    return updateInfo
  }

  private fun getPluginIntIdByUpdateId(updateId: Int): Int? {
    updateIdToPluginIdMapping[updateId]?.let { return it }

    val pluginUpdateBean = pluginRepositoryInstance.pluginUpdateManager.getUpdateById(updateId) ?: return null
    val pluginId = pluginUpdateBean.pluginId
    updateIdToPluginIdMapping[updateId] = pluginId
    return pluginId
  }

  fun getPluginInfoByUpdateId(updateId: Int): UpdateInfo? {
    val pluginId = getPluginIntIdByUpdateId(updateId) ?: return null
    return getOrRequestInfo(MarketplaceUpdate(pluginId, updateId))
  }

  private fun getCachedInfo(marketplaceUpdate: MarketplaceUpdate): UpdateInfo? {
    val optional = metadataCache[marketplaceUpdate]
    if (optional.isPresent) {
      //Return up-to-date metadata.
      return optional.get()
    }
    return null
  }

  private fun getOrRequestInfo(marketplaceUpdate: MarketplaceUpdate): UpdateInfo? {
    val cachedInfo = getCachedInfo(marketplaceUpdate)
    if (cachedInfo != null) {
      return cachedInfo
    }
    val (pluginId, updateId) = marketplaceUpdate
    val updateMetadata = pluginRepositoryInstance.pluginUpdateManager.getIntellijUpdateMetadata(pluginId, updateId)
      ?: return null
    return createAndCacheUpdateInfo(updateMetadata, pluginId)
  }

  @Suppress("unused") //Used in API Watcher.
  fun getPluginInfosForManyUpdateIds(updateIds: List<Int>): Map<Int, UpdateInfo> {
    val pluginAndUpdateIds = arrayListOf<Pair<PluginId, UpdateId>>()
    for (updateId in updateIds) {
      val pluginId = getPluginIntIdByUpdateId(updateId)
      if (pluginId != null) {
        pluginAndUpdateIds += pluginId to updateId
      }
    }
    return getPluginInfosForManyPluginIdsAndUpdateIds(pluginAndUpdateIds)
  }

  @Suppress("unused")
  fun getPluginChannels(pluginId: String): List<String> {
    val pluginBean = getPluginByXmlId(pluginId) ?: return emptyList()
    return pluginRepositoryInstance.pluginManager.getPluginChannels(pluginBean.id)
  }

  fun getPluginInfosForManyPluginIdsAndUpdateIds(pluginAndUpdateIds: List<Pair<Int, Int>>): Map<Int, UpdateInfo> {
    val toRequest = arrayListOf<Pair<PluginId, UpdateId>>()
    val result = hashMapOf<UpdateId, UpdateInfo>()
    for ((pluginId, updateId) in pluginAndUpdateIds) {
      val cachedInfo = getCachedInfo(MarketplaceUpdate(pluginId, updateId))
      if (cachedInfo != null) {
        result[updateId] = cachedInfo
      } else {
        toRequest += pluginId to updateId
      }
    }
    if (toRequest.isNotEmpty()) {
      val metadataBatch = pluginRepositoryInstance.pluginUpdateManager.getIntellijUpdateMetadataBatch(toRequest)
      val updateIdToPluginId = toRequest.associateBy({ it.second }, { it.first })
      for ((updateId, metadata) in metadataBatch) {
        val pluginId = updateIdToPluginId.getValue(updateId)
        result[updateId] = createAndCacheUpdateInfo(metadata, pluginId)
      }
    }
    return result
  }

  private fun getBrowserUrl(pluginId: Int) =
    URL("${repositoryURL.toExternalForm().trimEnd('/')}/plugin/$pluginId")

  private fun getDownloadUrl(updateId: Int) =
    URL("${repositoryURL.toExternalForm().trimEnd('/')}/plugin/download/?noStatistic=true&updateId=$updateId")

  private fun String?.prepareIdeVersion(): IdeVersion? =
    if (this == null || this == "" || this == "0.0") {
      null
    } else {
      IdeVersion.createIdeVersionIfValid(this)
    }

  private fun parseSourceCodeUrl(url: String?): URL? {
    if (url.isNullOrBlank()) {
      return null
    }
    return try {
      URL(url)
    } catch (_: MalformedURLException) {
      null
    }
  }

  private fun UpdateInfo.toMarketplaceUpdate() = MarketplaceUpdate(pluginIntId, updateId)

  override val presentableName
    get() = "JetBrains Marketplace ${repositoryURL.toExternalForm()}"

  override fun toString() = presentableName

  private companion object {

    private val DEFAULT_URL = URL("https://plugins.jetbrains.com")
    private val errorBodyMapper = ObjectMapper()

    private const val COMPATIBLE_PLUGINS_REJECTED_OFFSET = 10000
    private const val COMPATIBLE_PLUGINS_MAX_ERROR = "Invalid max value: 1000. Should be in 1..10000."

    private const val COMPATIBLE_PLUGINS_PAGE_SIZE = 1000 // Max page size allowed by the backing Plugin Search Service

    private const val COMPATIBLE_PLUGINS_PAGE_FETCH_DELAY_MS = 1000L // Rate limiting between pages

  }

  private fun IdeVersion?.intern() = ideVersionInterner.intern(this)

  private class IdeVersionInterner {

    private val pool = ConcurrentHashMap<IdeVersion, String>()

    fun intern(version: IdeVersion?) = version?.let {
      pool.computeIfAbsent(version) {
        it.asString()
      }
    }
  }

  private data class MarketplaceUpdate(val pluginId: Int, val updateId: Int)
}
