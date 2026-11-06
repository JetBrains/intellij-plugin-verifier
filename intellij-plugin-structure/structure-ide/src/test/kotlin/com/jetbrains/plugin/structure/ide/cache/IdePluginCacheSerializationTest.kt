package com.jetbrains.plugin.structure.ide.cache

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.kotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import com.jetbrains.plugin.structure.base.plugin.PluginCreationSuccess
import com.jetbrains.plugin.structure.base.utils.contentBuilder.buildDirectory
import com.jetbrains.plugin.structure.intellij.plugin.IdePlugin
import com.jetbrains.plugin.structure.intellij.plugin.IdePluginManager
import com.jetbrains.plugin.structure.intellij.plugin.InlineDeclaredModuleV2Dependency
import com.jetbrains.plugin.structure.intellij.plugin.module.IdeModule
import com.jetbrains.plugin.structure.intellij.version.IdeVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

class IdePluginCacheSerializationTest {
  @Rule
  @JvmField
  val temporaryFolder = TemporaryFolder()

  private val mapper = ObjectMapper().registerModule(kotlinModule())

  @Test
  fun `dependencies and content module metadata survive a cache round-trip`() {
    val ideRoot = temporaryFolder.newFolder("ide").toPath()
    val original = createPlugin(ideRoot)
    val restored = roundTrip(original, ideRoot)

    // Sanity: the fixture really exercises the typed dependencies
    val resolved = original.modulesDescriptors.flatMap { it.resolvedDependencies }
    assertTrue(resolved.any { it is InlineDeclaredModuleV2Dependency.Plugin })
    assertTrue(resolved.any { it is InlineDeclaredModuleV2Dependency.Module })
    assertTrue(original.modulesDescriptors.any { it.declaredDependencies != it.resolvedDependencies })

    @Suppress("DEPRECATION")
    assertEquals(original.dependencies, restored.dependencies)
    assertEquals(original.contentModules, restored.contentModules)
    assertEquals(original.modulesDescriptors.size, restored.modulesDescriptors.size)
    original.modulesDescriptors.zip(restored.modulesDescriptors).forEach { (o, r) ->
      assertEquals(o::class, r::class)
      assertEquals(o.moduleDefinition, r.moduleDefinition)
      assertEquals(o.resolvedDependencies, r.resolvedDependencies)
      assertEquals(o.declaredDependencies, r.declaredDependencies)
    }
    assertEquals(
      original.optionalDescriptors.map { it.dependency },
      restored.optionalDescriptors.map { it.dependency }
    )
    assertEquals("intellij.platform.backend", restored.contentModules.single { it.name == "example.inline" }.requiredIfAvailable)
  }

  @Test
  fun `IDE module keeps its type and defined modules across a cache round-trip`() {
    val ideRoot = temporaryFolder.newFolder("ide").toPath()
    val source = createPlugin(ideRoot)
    val original = IdeModule.clone(source, "intellij.example.ide.module", source.classpath, IdeVersion.createIdeVersion("IU-263.1"))
    val restored = roundTrip(original, ideRoot)

    assertTrue("Expected IdeModule, got ${restored::class.simpleName}", restored is IdeModule)
    assertEquals(original.pluginId, restored.pluginId)
    assertEquals(original.pluginVersion, restored.pluginVersion)
    @Suppress("DEPRECATION")
    assertEquals(original.definedModules, restored.definedModules)
    assertTrue(restored.hasDefinedModuleWithId("example.inline"))
    @Suppress("DEPRECATION")
    assertEquals(original.dependencies, restored.dependencies)
    assertEquals(original.pluginAliases, restored.pluginAliases)
    assertEquals(original.moduleVisibility, restored.moduleVisibility)
    assertEquals(original.extensions.keys, restored.extensions.keys)
    assertEquals(original.classpath.entries.map { it.path }, restored.classpath.entries.map { it.path })
  }

  private fun roundTrip(plugin: IdePlugin, ideRoot: Path): IdePlugin {
    val json = mapper.writeValueAsString(plugin.toCachedPluginData(ideRoot, newXmlOutputter()))
    return mapper.readValue<CachedPluginData>(json).toIdePlugin(ideRoot, newSaxBuilder())
  }

  private fun createPlugin(ideRoot: Path): IdePlugin {
    val pluginDir = buildDirectory(ideRoot.resolve("plugins/example")) {
      dir("META-INF") {
        file("plugin.xml", PLUGIN_XML)
        file("optional.xml", "<idea-plugin />")
      }
      file("example.file.xml", FILE_MODULE_XML)
    }
    val result = IdePluginManager.createManager().createPlugin(pluginDir, validateDescriptor = false)
    assertTrue("Expected a successfully created plugin but got $result", result is PluginCreationSuccess)
    return (result as PluginCreationSuccess).plugin
  }

  private companion object {
    val PLUGIN_XML = """
      <idea-plugin>
        <id>com.example.plugin</id>
        <name>Example</name>
        <version>1.0</version>
        <vendor>JetBrains</vendor>
        <depends>com.intellij.modules.platform</depends>
        <depends optional="true" config-file="optional.xml">com.example.optional</depends>
        <dependencies>
          <plugin id="com.example.v2plugin"/>
        </dependencies>
        <content namespace="jetbrains">
          <module name="example.inline" required-if-available="intellij.platform.backend"><![CDATA[
            <idea-plugin>
              <dependencies>
                <plugin id="com.example.v2plugin"/>
                <plugin id="com.intellij.java"/>
                <module name="intellij.platform.vcs"/>
              </dependencies>
            </idea-plugin>
          ]]></module>
          <module name="example.file" loading="required"/>
        </content>
      </idea-plugin>
    """.trimIndent()

    val FILE_MODULE_XML = """
      <idea-plugin>
        <dependencies>
          <plugin id="com.example.v2plugin"/>
          <plugin id="org.jetbrains.kotlin"/>
          <module name="intellij.platform.lang"/>
        </dependencies>
      </idea-plugin>
    """.trimIndent()
  }
}
