/*
 * Copyright 2000-2026 JetBrains s.r.o. and other contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package com.jetbrains.pluginverifier.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.jetbrains.plugin.structure.intellij.version.IdeVersion
import com.jetbrains.pluginverifier.repository.repositories.marketplace.MarketplaceRepository
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import org.jetbrains.intellij.pluginRepository.PluginRepositoryException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.TimeUnit

class MarketplacePaginationTest {
  private val build = IdeVersion.createIdeVersion("IU-261.1234.5")

  @Test
  fun `known page error uses collected IDs and reports incomplete coverage once`() = withMarketplace { server, repository ->
    server.enqueueFullPages(10)
    server.enqueue(MockResponse().setResponseCode(400).setBody(maxErrorBody))
    server.enqueue(MockResponse().setBody("""[{"id":42,"pluginId":7,"pluginXmlId":"plugin-9999","version":"1.0"}]"""))
    server.enqueue(MockResponse().setBody("""{"id":42,"xmlId":"plugin-9999","name":"Plugin","description":"","version":"1.0"}"""))
    val incompleteCoverage = mutableListOf<Int>()

    val plugins = repository.getLastCompatiblePlugins(build, incompleteCoverage::add)

    assertEquals(listOf("plugin-9999"), plugins.map { it.pluginId })
    assertEquals(listOf(10000), incompleteCoverage)
    server.assertPageRequests(11)
    server.assertUpdateRequest(10000)
  }

  @Test
  fun `a successful page at offset 10000 continues pagination`() = withMarketplace { server, repository ->
    server.enqueueFullPages(11)
    server.enqueue(MockResponse().setBody("""["plugin-11000"]"""))
    server.enqueue(MockResponse().setBody("[]"))

    repository.getLastCompatiblePlugins(build) { error("Unexpected incomplete coverage for $it IDs") }

    server.assertPageRequests(12)
    server.assertUpdateRequest(11001)
  }

  @Test
  fun `a different HTTP 400 at offset 10000 is propagated`() = withMarketplace { server, repository ->
    server.enqueueFullPages(10)
    val body = "Invalid offset value"
    server.enqueue(MockResponse().setResponseCode(400).setBody(body))

    val error = assertThrows(PluginRepositoryException::class.java) {
      repository.getLastCompatiblePlugins(build) { error("Unexpected incomplete coverage for $it IDs") }
    }
    assertEquals(body, error.message?.lineSequence()?.first())
    server.assertPageRequests(11)
  }

  @Test
  fun `the same body with HTTP 500 at offset 10000 is propagated`() = withMarketplace { server, repository ->
    server.enqueueFullPages(10)
    server.enqueue(MockResponse().setResponseCode(500).setBody(maxErrorBody))

    val error = assertThrows(PluginRepositoryException::class.java) {
      repository.getLastCompatiblePlugins(build) { error("Unexpected incomplete coverage for $it IDs") }
    }
    assertEquals(maxErrorBody, error.message?.lineSequence()?.first())
    server.assertPageRequests(11)
  }

  @Test
  fun `the same HTTP 400 at offset zero is propagated`() = withMarketplace { server, repository ->
    server.enqueue(MockResponse().setResponseCode(400).setBody(maxErrorBody))

    val error = assertThrows(PluginRepositoryException::class.java) {
      repository.getLastCompatiblePlugins(build) { error("Unexpected incomplete coverage for $it IDs") }
    }
    assertEquals(maxErrorBody, error.message?.lineSequence()?.first())
    server.assertPageRequests(1)
  }

  private fun withMarketplace(test: (MockWebServer, MarketplaceRepository) -> Unit) {
    MockWebServer().use { server ->
      server.dispatcher = QueueDispatcher().apply { setFailFast(true) }
      server.start()
      test(server, MarketplaceRepository(server.url("/").toUrl(), waitBetweenPages = {}))
    }
  }

  private fun MockWebServer.enqueueFullPages(pageCount: Int) {
    repeat(pageCount) { page ->
      val ids = List(1000) { index -> "plugin-${page * 1000 + index}" }
      enqueue(MockResponse().setBody(mapper.writeValueAsString(ids)))
    }
  }

  private fun MockWebServer.assertPageRequests(pageCount: Int) {
    repeat(pageCount) { page ->
      val url = checkNotNull(takeRequest(1, TimeUnit.SECONDS)?.requestUrl)
      assertEquals("/api/search", url.encodedPath)
      assertEquals(build.asString(), url.queryParameter("build"))
      assertEquals("1000", url.queryParameter("max"))
      assertEquals((page * 1000).toString(), url.queryParameter("offset"))
    }
  }

  private fun MockWebServer.assertUpdateRequest(idCount: Int) {
    val request = checkNotNull(takeRequest(1, TimeUnit.SECONDS))
    assertEquals("/api/search/compatibleUpdates", request.path)
    val ids = mapper.readTree(request.body.readUtf8()).get("pluginXMLIds").map { it.asText() }
    assertEquals(List(idCount) { "plugin-$it" }, ids)
  }

  private companion object {
    val mapper = ObjectMapper()
    const val maxErrorBody = """{"statusCode":400,"message":"Invalid max value: 1000. Should be in 1..10000."}"""
  }
}
