/*
 * Copyright 2000-2026 JetBrains s.r.o. and other contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package com.jetbrains.pluginverifier.plugin

import com.jetbrains.plugin.structure.base.utils.contentBuilder.buildZipFile
import com.jetbrains.plugin.structure.intellij.plugin.PluginArchiveManager
import com.jetbrains.pluginverifier.plugin.resolution.PluginInfo
import com.jetbrains.pluginverifier.repository.files.IdleFileLock
import com.jetbrains.pluginverifier.tests.BasePluginTest
import com.jetbrains.pluginverifier.tests.mocks.createPluginArchiveManager
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Path

/**
 * A plugin under verification is published on the Marketplace, so [DefaultPluginDetailsProvider] parses it
 * with the rules for existing plugins and ignores a release version that doesn't match the plugin version.
 */
class PublishedPluginValidationTest : BasePluginTest() {

  private lateinit var pluginArchiveManager: PluginArchiveManager

  @Before
  fun setUp() {
    pluginArchiveManager = temporaryFolder.createPluginArchiveManager()
  }

  @After
  fun tearDown() {
    pluginArchiveManager.close()
  }

  @Test
  fun `plugin name with invalid characters is accepted`() {
    val result = provideDetails(ideaPlugin(pluginId = "com.example", pluginName = "Some Plugin™"))

    assertTrue(result.toString(), result is PluginDetailsProvider.Result.Provided)
  }

  @Test
  fun `release version that does not match the plugin version is accepted`() {
    val result = provideDetails(
      ideaPlugin(pluginId = "com.example", pluginVersion = "2.1") +
        """<product-descriptor code="ABC" release-date="20240101" release-version="20"/>"""
    )

    assertTrue(result.toString(), result is PluginDetailsProvider.Result.Provided)
  }

  @Test
  fun `since build out of range still makes the plugin invalid`() {
    val result = provideDetails(ideaPlugin(pluginId = "com.example", sinceBuild = "129.1"))

    assertTrue(result.toString(), result is PluginDetailsProvider.Result.InvalidPlugin)
  }

  private fun provideDetails(descriptorContent: String): PluginDetailsProvider.Result {
    val pluginInfo = PluginInfo("com.example", "Some Plugin", "1", vendor = "vendor")
    return DefaultPluginDetailsProvider(pluginArchiveManager).use { provider ->
      provider.providePluginDetails(pluginInfo, IdleFileLock(pluginZip(descriptorContent))).also { it.close() }
    }
  }

  private fun pluginZip(descriptorContent: String): Path =
    buildZipFile(temporaryFolder.newFile("plugin.zip").toPath()) {
      dir("SomePlugin") {
        dir("lib") {
          zip("plugin.jar") {
            dir("META-INF") {
              file("plugin.xml") {
                """
                  <idea-plugin>
                    $descriptorContent
                  </idea-plugin>
                """
              }
            }
          }
        }
      }
    }
}
