/*
 * Copyright 2000-2026 JetBrains s.r.o. and other contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package com.jetbrains.plugin.structure.intellij.plugin.module

import com.jetbrains.plugin.structure.base.plugin.PluginIcon
import com.jetbrains.plugin.structure.base.plugin.ThirdPartyDependency
import com.jetbrains.plugin.structure.intellij.beans.ModuleBean
import com.jetbrains.plugin.structure.intellij.plugin.*
import com.jetbrains.plugin.structure.intellij.plugin.Classpath.Companion.EMPTY
import com.jetbrains.plugin.structure.intellij.version.IdeVersion
import org.jdom2.Document
import org.jdom2.Element

typealias Dependency = ModuleBean.ModuleDependency
typealias Resource = ModuleBean.ResourceRoot

class IdeModule(override val pluginId: String,
                override val pluginVersion: String? = null,
                override val classpath: Classpath = EMPTY,
                override val hasPackagePrefix: Boolean) : IdePlugin {
  val moduleDependencies = mutableListOf<Dependency>()
  val resources = mutableListOf<Resource>()
  override var underlyingDocument = Document()

  override val extensions = mutableMapOf<String, List<Element>>()
  override val appContainerDescriptor = MutableIdePluginContentDescriptor()
  override val projectContainerDescriptor = MutableIdePluginContentDescriptor()
  override val moduleContainerDescriptor = MutableIdePluginContentDescriptor()

  private val _dependsList = mutableListOf<DependsPluginDependency>()
  override val dependsList: List<DependsPluginDependency> get() = _dependsList

  fun addDepends(depends: DependsPluginDependency) = _dependsList.add(depends)

  private val _contentModuleDependencies = mutableListOf<ContentModuleDependency>()
  override val contentModuleDependencies: List<ContentModuleDependency> get() = _contentModuleDependencies

  fun addContentModuleDependency(moduleDependency: ContentModuleDependency) = _contentModuleDependencies.add(moduleDependency)

  private val _pluginMainModuleDependencies = mutableListOf<PluginMainModuleDependency>()
  override val pluginMainModuleDependencies: List<PluginMainModuleDependency> get() = _pluginMainModuleDependencies

  fun addPluginMainModuleDependency(pluginMainModuleDependency: PluginMainModuleDependency) = _pluginMainModuleDependencies.add(pluginMainModuleDependency)

  override val contentModules: List<Module> = emptyList()

  @Deprecated("contains mixed dependencies, including ones that belong to content modules; see dependsList, pluginMainModuleDependencies, contentModuleDependencies")
  override val dependencies: List<PluginDependency>
    get() = reconstructDependencies()

  private val _pluginAliases: MutableSet<String> = mutableSetOf()
  override val pluginAliases: Set<String> get() = _pluginAliases

  fun addPluginAlias(alias: String) = _pluginAliases.add(alias)

  private val _definedModules = mutableSetOf<String>()

  fun addDefinedModule(moduleId: String) = _definedModules.add(moduleId)

  override var moduleVisibility: ModuleVisibility = ModuleVisibility.PRIVATE

  @Deprecated("use either pluginAliases or contentModules")
  override val definedModules: Set<String> get() = _definedModules + pluginAliases + setOf(pluginId)

  override fun hasDefinedModuleWithId(id: String): Boolean =
    _definedModules.contains(id) || pluginAliases.contains(id) || pluginId == id

  override val optionalDescriptors = emptyList<OptionalPluginDescriptor>()
  override val modulesDescriptors = emptyList<ModuleDescriptor>()

  override val pluginName = null
  override val originalFile = null
  override val productDescriptor = null
  override val useIdeClassLoader = false
  @Deprecated("See IdePlugin::isV2")
  override val isV2 = true
  override val kotlinPluginMode: KotlinPluginMode = KotlinPluginMode.Implicit
  override val url = null
  override val changeNotes = null
  override val description = null
  override val vendor = null
  override val vendorEmail = null
  override val vendorUrl = null

  override val sinceBuild = null
  override val untilBuild = null
  override val icons = emptyList<PluginIcon>()
  override val declaredThemes = emptyList<IdeTheme>()
  override val incompatibleWith = emptyList<String>()
  override val isImplementationDetail = false
  override val hasDotNetPart = false
  override val thirdPartyDependencies: List<ThirdPartyDependency> = emptyList()

  override fun isCompatibleWithIde(ideVersion: IdeVersion) = true

  override fun toString(): String = "module: $pluginId"

  companion object {
    /**
     * Converts general plugin into an [com.jetbrains.plugin.structure.intellij.plugin.module.IdeModule] instance.
     * This is a module that is an integral part of the IDE Platform.
     * Always returns a new, fresh, copy of the [plugin].
     * @param plugin the plugin to be converted.
     * @param pluginId the identifier of the module.
     * Usually, this needs to be provided explicitly,
     * as the IDE module does not have an identifier in the plugin descriptor `<id>` element.
     * @param classpath a specific classpath that is used for this IDE module
     * @param ideVersion the version of the IDE Platform that this IDE module belongs to.
     * Usually, this needs to be provided explicitly,
     * as the IDE module does not have a version in the plugin descriptor `<version>` element.
     */
    @Throws(IllegalArgumentException::class)
    fun clone(plugin: IdePlugin, pluginId: String, classpath: Classpath, ideVersion: IdeVersion): IdeModule {
      return IdeModule(pluginId, pluginVersion = ideVersion.asStringWithoutProductCode(), classpath, hasPackagePrefix = plugin.hasPackagePrefix).apply {
        underlyingDocument = plugin.underlyingDocument.clone()

        extensions.putAll(plugin.extensions)
        plugin.dependsList.forEach { addDepends(it) }
        plugin.contentModuleDependencies.forEach { addContentModuleDependency(it) }
        plugin.pluginMainModuleDependencies.forEach { addPluginMainModuleDependency(it) }
        moduleVisibility = plugin.moduleVisibility
        _pluginAliases.addAll(plugin.pluginAliases)
        _definedModules.addAll(plugin.definedModules)

        appContainerDescriptor.copyFrom(plugin.appContainerDescriptor)
        projectContainerDescriptor.copyFrom(plugin.projectContainerDescriptor)
        moduleContainerDescriptor.copyFrom(plugin.moduleContainerDescriptor)
      }
    }
  }
}

private fun MutableIdePluginContentDescriptor.copyFrom(descriptor: IdePluginContentDescriptor) {
  services.addAll(descriptor.services)
  components.addAll(descriptor.components)
  listeners.addAll(descriptor.listeners)
  extensionPoints.addAll(descriptor.extensionPoints)
}

