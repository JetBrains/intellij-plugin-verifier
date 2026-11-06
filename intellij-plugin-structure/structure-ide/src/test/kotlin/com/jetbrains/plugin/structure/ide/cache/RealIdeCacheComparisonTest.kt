package com.jetbrains.plugin.structure.ide.cache

import com.jetbrains.plugin.structure.ide.Ide
import com.jetbrains.plugin.structure.ide.ProductInfoBasedIdeManager
import com.jetbrains.plugin.structure.intellij.plugin.IdePlugin
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Path

/**
 * Loads a real IDE fresh and through the IDE structure cache and compares every bundled plugin.
 * Runs only when the `IDE_PATH` environment variable points to an unpacked IDE.
 */
class RealIdeCacheComparisonTest {
  @Rule
  @JvmField
  val temporaryFolder = TemporaryFolder()

  @Test
  fun `cached IDE matches freshly parsed IDE`() {
    val idePath = System.getenv("IDE_PATH")?.let { Path.of(it) }
    assumeTrue("IDE_PATH not set", idePath != null)
    idePath!!
    val cacheDir = temporaryFolder.newFolder("ideCache").toPath()

    var start = System.nanoTime()
    val freshIde = ProductInfoBasedIdeManager().createIde(idePath)
    val fresh = freshIde.bundledPlugins
    val freshMs = (System.nanoTime() - start) / 1_000_000

    // Populate the cache (parses again), then load from it
    ProductInfoBasedIdeManager(ideStructureCache = DiskIdeStructureCache(cacheDir)).createIde(idePath).bundledPlugins
    start = System.nanoTime()
    val cachedIde: Ide = ProductInfoBasedIdeManager(ideStructureCache = DiskIdeStructureCache(cacheDir)).createIde(idePath)
    val cached = cachedIde.bundledPlugins
    val cachedMs = (System.nanoTime() - start) / 1_000_000
    assertTrue("Expected the second load to come from the cache, got ${cachedIde::class.simpleName}", cachedIde is CachedIde)

    println("Fresh parse: $freshMs ms, cached load: $cachedMs ms, plugins: ${fresh.size} / ${cached.size}")
    println("Cache file size: ${cacheDir.toFile().listFiles()!!.sumOf { it.length() } / 1024} KiB")
    println("Fresh plugin types: " + fresh.groupingBy { it::class.simpleName }.eachCount())

    val mismatches = linkedMapOf<String, MutableList<String>>()
    fun record(field: String, plugin: IdePlugin, detail: String) {
      mismatches.getOrPut(field) { mutableListOf() } += "${plugin.pluginId}: $detail"
    }

    if (fresh.map { it.pluginId } != cached.map { it.pluginId }) {
      record("plugin order/ids", fresh.first(), "fresh=${fresh.map { it.pluginId }.take(5)}… cached=${cached.map { it.pluginId }.take(5)}…")
    }
    val cachedById = cached.groupBy { it.pluginId }
    fresh.forEachIndexed { i, f ->
      val c = cached.getOrNull(i)?.takeIf { it.pluginId == f.pluginId } ?: cachedById[f.pluginId]?.first()
      if (c == null) { record("missing", f, "not in cache"); return@forEachIndexed }
      fun check(field: String, a: Any?, b: Any?) { if (a != b) record(field, f, "fresh=$a cached=$b") }
      check("class", f::class.simpleName, c::class.simpleName)
      check("pluginName", f.pluginName, c.pluginName)
      check("pluginVersion", f.pluginVersion, c.pluginVersion)
      @Suppress("DEPRECATION")
      check("dependencies", f.dependencies, c.dependencies)
      check("dependsList", f.dependsList, c.dependsList)
      check("contentModuleDependencies", f.contentModuleDependencies.map { it.moduleName to it.namespace }, c.contentModuleDependencies.map { it.moduleName to it.namespace })
      check("pluginMainModuleDependencies", f.pluginMainModuleDependencies.map { it.pluginId }, c.pluginMainModuleDependencies.map { it.pluginId })
      check("definedModules", f.definedModules, c.definedModules)
      check("pluginAliases", f.pluginAliases, c.pluginAliases)
      check("contentModules", f.contentModules, c.contentModules)
      check("moduleVisibility", f.moduleVisibility, c.moduleVisibility)
      check("hasPackagePrefix", f.hasPackagePrefix, c.hasPackagePrefix)
      check("isImplementationDetail", f.isImplementationDetail, c.isImplementationDetail)
      check("useIdeClassLoader", f.useIdeClassLoader, c.useIdeClassLoader)
      check("classpath", f.classpath.entries.map { it.path to it.origin }, c.classpath.entries.map { it.path to it.origin })
      check("originalFile", f.originalFile, c.originalFile)
      check("incompatibleWith", f.incompatibleWith, c.incompatibleWith)
      check("extensions keys", f.extensions.keys, c.extensions.keys)
      check("modulesDescriptors names", f.modulesDescriptors.map { it.name }, c.modulesDescriptors.map { it.name })
      f.modulesDescriptors.zip(c.modulesDescriptors).forEach { (fm, cm) ->
        check("moduleDescriptor class", fm::class.simpleName, cm::class.simpleName)
        check("moduleDefinition", fm.moduleDefinition, cm.moduleDefinition)
        check("resolvedDependencies", fm.resolvedDependencies, cm.resolvedDependencies)
        check("declaredDependencies", fm.declaredDependencies, cm.declaredDependencies)
        check("module.classpath", fm.module.classpath.entries.map { it.path }, cm.module.classpath.entries.map { it.path })
        check("module.moduleVisibility", fm.module.moduleVisibility, cm.module.moduleVisibility)
        @Suppress("DEPRECATION")
        check("module.dependencies", fm.module.dependencies, cm.module.dependencies)
      }
      check("optionalDescriptors", f.optionalDescriptors.map { it.dependency.toString() + "@" + it.configurationFilePath },
        c.optionalDescriptors.map { it.dependency.toString() + "@" + it.configurationFilePath })
    }

    @Suppress("DEPRECATION")
    fresh.flatMap { it.definedModules }.toSet().forEach { moduleId ->
      val f = freshIde.findPluginByModule(moduleId)
      val c = cachedIde.findPluginByModule(moduleId)
      if (f?.pluginId != c?.pluginId || f?.javaClass != c?.javaClass) {
        mismatches.getOrPut("findPluginByModule") { mutableListOf() } += "$moduleId: fresh=$f cached=$c"
      }
    }

    if (mismatches.isEmpty()) {
      println("No mismatches")
    } else {
      mismatches.forEach { (field, list) ->
        println("MISMATCH $field: ${list.size} plugin(s)")
        list.take(3).forEach { println("    $it") }
      }
    }
    assertTrue("Cached IDE differs from the freshly parsed one: ${mismatches.keys}", mismatches.isEmpty())
  }
}
