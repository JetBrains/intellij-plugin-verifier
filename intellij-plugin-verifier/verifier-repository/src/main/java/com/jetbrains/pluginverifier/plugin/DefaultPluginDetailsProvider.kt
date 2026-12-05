/*
 * Copyright 2000-2026 JetBrains s.r.o. and other contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package com.jetbrains.pluginverifier.plugin

import com.jetbrains.plugin.structure.base.plugin.PluginCreationResult
import com.jetbrains.plugin.structure.base.plugin.PluginCreationSuccess
import com.jetbrains.plugin.structure.base.utils.Striped
import com.jetbrains.plugin.structure.base.utils.closeAll
import com.jetbrains.plugin.structure.intellij.classes.locator.CompileServerExtensionKey
import com.jetbrains.plugin.structure.intellij.classes.plugin.BundledPluginClassesFinder
import com.jetbrains.plugin.structure.intellij.classes.plugin.ClassSearchContext
import com.jetbrains.plugin.structure.intellij.classes.plugin.IdePluginClassesLocations
import com.jetbrains.plugin.structure.intellij.plugin.IdePlugin
import com.jetbrains.plugin.structure.intellij.plugin.PluginArchiveManager
import com.jetbrains.plugin.structure.intellij.problems.IgnoredLevel
import com.jetbrains.plugin.structure.intellij.problems.IntelliJPluginCreationResultResolver
import com.jetbrains.plugin.structure.intellij.problems.JetBrainsPluginCreationResultResolver
import com.jetbrains.plugin.structure.intellij.problems.LevelRemappingPluginCreationResultResolver
import com.jetbrains.plugin.structure.intellij.problems.PluginCreationResultResolver
import com.jetbrains.plugin.structure.intellij.problems.ReleaseVersionAndPluginVersionMismatch
import com.jetbrains.plugin.structure.intellij.problems.remapping.JsonUrlProblemLevelRemappingManager
import com.jetbrains.plugin.structure.intellij.resources.PluginArchiveResource
import com.jetbrains.plugin.structure.intellij.utils.DeletableOnClose
import com.jetbrains.pluginverifier.getConcurrencyLevel
import com.jetbrains.pluginverifier.repository.PluginInfo
import com.jetbrains.pluginverifier.repository.files.FileLock
import com.jetbrains.pluginverifier.repository.repositories.bundled.BundledPluginInfo
import com.jetbrains.pluginverifier.repository.repositories.dependency.DependencyPluginInfo
import java.io.Closeable
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.absolutePathString

/**
 * Provides plugin details with explicit support for bundled plugins that are provided by the Platform
 * or downloaded as a dependency from JetBrains Marketplace.
 *
 * Non-bundled plugins that aren't dependencies are handled by the delegate [PluginDetailsProviderImpl].
 * They are parsed with [publishedPluginProblemResolver].
 */
class DefaultPluginDetailsProvider(
  archiveManager: PluginArchiveManager
) : AbstractPluginDetailsProvider(archiveManager), AutoCloseable {

  private val nonBundledPluginDetailsProvider: PluginDetailsProviderImpl = PluginDetailsProviderImpl(archiveManager)

  private val dependencyDetailsProvider = DependencyDetailsProvider(archiveManager)

  private val dependencyProblemResolver: PluginCreationResultResolver =
    JetBrainsPluginCreationResultResolver.fromClassPathJson(IntelliJPluginCreationResultResolver())

  /**
   * The plugins under verification come from the Marketplace, so they are already published. The rules for a first
   * submission reject some of them before their code is checked: a plugin name with '™', as in published MDLCode 1.6.8,
   * or a release version that doesn't match the plugin version, as in published Symfony Support 2026.2.316.
   * Parse them as existing plugins, as `-submission-type existing -mute ReleaseVersionAndPluginVersionMismatch` does
   * for a plugin file.
   */
  private val publishedPluginProblemResolver: PluginCreationResultResolver =
    LevelRemappingPluginCreationResultResolver(
      JetBrainsPluginCreationResultResolver.fromClassPathJson(
        JsonUrlProblemLevelRemappingManager.fromClassPathJson().defaultExistingPluginResolver()
      ),
      mapOf(ReleaseVersionAndPluginVersionMismatch::class to IgnoredLevel),
      unwrapRemappedProblems = true,
    )

  private val extractedPluginLocationCache = ConcurrentHashMap<Path, PluginCreationResult<IdePlugin>>()

  private val closeableResources: MutableList<Closeable> = mutableListOf()

  override fun readPluginClasses(pluginInfo: PluginInfo, idePlugin: IdePlugin): IdePluginClassesLocations {
    return when (pluginInfo) {
      is BundledPluginInfo ->
        BundledPluginClassesFinder.findPluginClasses(idePlugin, additionalKeys = listOf(CompileServerExtensionKey),
          ClassSearchContext(archiveManager))

      is DependencyPluginInfo ->
        dependencyDetailsProvider.readPluginClasses(pluginInfo, idePlugin)

      else -> nonBundledPluginDetailsProvider.readPluginClasses(pluginInfo, idePlugin)
    }
  }

  private val createPluginLocks = Striped.lock(getConcurrencyLevel().coerceAtLeast(1))

  override fun createPlugin(pluginInfo: PluginInfo, pluginFileLock: FileLock): PluginCreationResult<IdePlugin> {
    return if (pluginInfo is DependencyPluginInfo) {
      val pluginArtifactPath = pluginFileLock.file
      val result = extractedPluginLocationCache[pluginArtifactPath]
      if (result != null) {
        eventLog.logCached(pluginArtifactPath)
        return result
      }
      synchronized(createPluginLocks.get(pluginArtifactPath.absolutePathString())) {
        val result = extractedPluginLocationCache[pluginArtifactPath]
        if (result != null) {
          eventLog.logCached(pluginArtifactPath)
          return result
        }
        idePluginManager
          .createPlugin(
            pluginArtifactPath,
            validateDescriptor = false,
            problemResolver = dependencyProblemResolver,
          ).also {
            eventLog.logExtracted(pluginArtifactPath)
            it.registerCloseableResources()
              .cacheExtractedDirectory(pluginArtifactPath)
          }
      }
    } else {
      idePluginManager.createPlugin(pluginFileLock.file, validateDescriptor = true, problemResolver = publishedPluginProblemResolver)
    }
  }

  private fun PluginCreationResult<IdePlugin>.registerCloseableResources() = apply {
    if (this is PluginCreationSuccess) {
      resources.forEach {
        if (it !is PluginArchiveResource) {
          closeableResources += DeletableOnClose.of(it)
        }
      }
    }
  }

  private fun PluginCreationResult<IdePlugin>.cacheExtractedDirectory(artifactPath: Path) = apply {
    if (this is PluginCreationSuccess) {
      extractedPluginLocationCache[artifactPath] = this
    }
  }

  override fun close() {
    archiveManager.delete()
    eventLog.clear()
    closeableResources.closeAll()
  }

  val closeableResourcesSize: Int
    get() = closeableResources.size

  val eventLog = EventLog()

  class EventLog : AbstractList<String>() {
    private val events: MutableList<String> = mutableListOf()
    private val cache: MutableMap<String, String> = HashMap()

    fun logCached(path: Path) = log(path, true)

    fun logExtracted(path: Path) = log(path, false)

    fun log(path: Path, isCached: Boolean) {
      val event = (if (isCached) "cached " else "extracted ") + path
      events += cache.getOrPut(event) { event }
    }

    override val size: Int
      get() = events.size

    override fun get(index: Int): String = events[index]

    fun clear() {
      cache.clear()
      events.clear()
    }
  }
}