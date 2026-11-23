/*
 * Copyright 2000-2026 JetBrains s.r.o. and other contributors. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package com.jetbrains.pluginverifier.tasks.twoTargets

import com.jetbrains.plugin.structure.base.utils.pluralize
import com.jetbrains.plugin.structure.base.utils.pluralizeWithNumber
import com.jetbrains.pluginverifier.PluginVerificationResult
import com.jetbrains.pluginverifier.PluginVerificationTarget
import com.jetbrains.pluginverifier.dependencies.ResolvedDependenciesGraph
import com.jetbrains.pluginverifier.dependencies.ResolvedPluginDependency
import com.jetbrains.pluginverifier.output.OutputOptions
import com.jetbrains.pluginverifier.output.html.HtmlResultPrinter
import com.jetbrains.pluginverifier.output.markdown.MarkdownResultPrinter
import com.jetbrains.pluginverifier.output.teamcity.TeamCityHistory
import com.jetbrains.pluginverifier.output.teamcity.TeamCityLog
import com.jetbrains.pluginverifier.output.teamcity.TeamCityResultPrinter
import com.jetbrains.pluginverifier.output.teamcity.TeamCityTest
import com.jetbrains.pluginverifier.output.useHtml
import com.jetbrains.pluginverifier.output.useMarkdown
import com.jetbrains.pluginverifier.repository.Browseable
import com.jetbrains.pluginverifier.repository.PluginInfo
import com.jetbrains.pluginverifier.repository.repositories.marketplace.UpdateInfo
import com.jetbrains.pluginverifier.results.location.toReference
import com.jetbrains.pluginverifier.results.problems.*
import com.jetbrains.pluginverifier.results.reference.SymbolicReference
import com.jetbrains.pluginverifier.tasks.TaskResult
import com.jetbrains.pluginverifier.tasks.TaskResultPrinter
import com.jetbrains.pluginverifier.usages.ApiUsage
import com.jetbrains.pluginverifier.usages.deprecated.DeprecatedApiUsage
import com.jetbrains.pluginverifier.usages.experimental.ExperimentalApiUsage
import com.jetbrains.pluginverifier.usages.internal.InternalApiUsage
import org.slf4j.Logger
import org.slf4j.LoggerFactory

private val LOG: Logger = LoggerFactory.getLogger(TwoTargetsResultPrinter::class.java)

class TwoTargetsResultPrinter : TaskResultPrinter {

  override fun printResults(taskResult: TaskResult, outputOptions: OutputOptions) {
    with(taskResult as TwoTargetsVerificationResults) {
      if (outputOptions.teamCityLog != null) {
        LOG.info("TeamCity output: started")
        val tTc = System.currentTimeMillis()
        val newTcHistory = printResultsOnTeamCity(this, outputOptions.teamCityLog)
        LOG.info("TeamCity output: done in {}ms", System.currentTimeMillis() - tTc)
        outputOptions.postProcessTeamCityTests(newTcHistory)
      } else {
        println("Enable TeamCity results printing option (-team-city or -tc) to see the results in TeamCity builds format.")
      }

      if (outputOptions.useHtml()) {
        LOG.info("HTML output: started (base={})", baseTarget)
        val tHtmlBase = System.currentTimeMillis()
        HtmlResultPrinter.create(baseTarget, outputOptions).use { it.printResults(baseResults) }
        LOG.info("HTML output: base done in {}ms", System.currentTimeMillis() - tHtmlBase)

        LOG.info("HTML output: started (new={})", newTarget)
        val tHtmlNew = System.currentTimeMillis()
        HtmlResultPrinter.create(newTarget, outputOptions).use { it.printResults(newResults) }
        LOG.info("HTML output: new done in {}ms", System.currentTimeMillis() - tHtmlNew)
      } else {
        LOG.info("HTML output: skipped")
      }

      if (outputOptions.useMarkdown()) {
        LOG.info("Markdown output: started (base={})", baseTarget)
        val tMdBase = System.currentTimeMillis()
        MarkdownResultPrinter.create(baseTarget, outputOptions).printResults(baseResults)
        LOG.info("Markdown output: base done in {}ms", System.currentTimeMillis() - tMdBase)

        LOG.info("Markdown output: started (new={})", newTarget)
        val tMdNew = System.currentTimeMillis()
        MarkdownResultPrinter.create(newTarget, outputOptions).printResults(newResults)
        LOG.info("Markdown output: new done in {}ms", System.currentTimeMillis() - tMdNew)
      } else {
        LOG.info("Markdown output: skipped")
      }
    }
  }

  /**
   * (Problem type)
   *   (Short description)
   *     (Affected plugin #1)
   *       <Plugin coordinates>
   *       <Full description>
   *     (Affected plugin #2)
   *       <Plugin coordinates>
   *       <Full description>
   *   (Short description)
   *     ...
   * (Problem type)
   *   ...
   */
  private fun printResultsOnTeamCity(twoTargetsVerificationResults: TwoTargetsVerificationResults, tcLog: TeamCityLog): TeamCityHistory {
    val failedTests = arrayListOf<TeamCityTest>()

    val baseTarget = twoTargetsVerificationResults.baseTarget
    val newTarget = twoTargetsVerificationResults.newTarget

    LOG.info(
      "printResultsOnTeamCity: base={} results  new={} results",
      twoTargetsVerificationResults.baseResults.size,
      twoTargetsVerificationResults.newResults.size
    )

    // Phase 1: compute per-plugin new problems
    val t1 = System.currentTimeMillis()
    val allPlugin2Problems = hashMapOf<PluginInfo, MutableSet<CompatibilityProblem>>()
    val pluginToTwoResults = twoTargetsVerificationResults.getPluginToTwoResults()
    for ((plugin, twoResults) in pluginToTwoResults) {
      allPlugin2Problems.getOrPut(plugin) { hashSetOf() } += twoResults.newProblems
    }
    LOG.info("Phase 1 (plugin→problems): {}ms  {} plugins with new problems", System.currentTimeMillis() - t1, allPlugin2Problems.size)

    // Phase 2: invert to problem→plugins
    val t2 = System.currentTimeMillis()
    val allProblem2Plugins: MutableMap<CompatibilityProblem, MutableSet<PluginInfo>> = hashMapOf()
    for ((plugin, problems) in allPlugin2Problems) {
      for (problem in problems) {
        allProblem2Plugins.getOrPut(problem) { hashSetOf() } += plugin
      }
    }
    val allProblems = allProblem2Plugins.keys
    LOG.info("Phase 2 (problem→plugins inversion): {}ms  {} distinct problems", System.currentTimeMillis() - t2, allProblems.size)

    val newPluginIdToVerifications = hashMapOf<String, MutableList<PluginVerificationResult>>()
    if (newTarget is PluginVerificationTarget.IDE) {
      for (result in twoTargetsVerificationResults.newResults) {
        newPluginIdToVerifications.getOrPut(result.plugin.pluginId) { arrayListOf() } += result
      }
    }

    // Phase 3: index base API usages for annotation lookup
    val t3 = System.currentTimeMillis()
    val oldApiUsages = hashMapOf<SymbolicReference, MutableList<ApiUsage>>()
    for (baseResult in twoTargetsVerificationResults.baseResults) {
      if (baseResult is PluginVerificationResult.Verified) {
        val apiUsages = baseResult.deprecatedUsages.asSequence() +
          baseResult.experimentalApiUsages.asSequence() +
          baseResult.internalApiUsages.asSequence() +
          baseResult.nonExtendableApiUsages +
          baseResult.overrideOnlyMethodUsages
        for (apiUsage in apiUsages) {
          oldApiUsages.getOrPut(apiUsage.apiReference) { arrayListOf() } += apiUsage
        }
      }
    }
    LOG.info("Phase 3 (oldApiUsages index): {}ms  {} distinct API references", System.currentTimeMillis() - t3, oldApiUsages.size)

    // Phase 4: emit TC test suites / tests
    val suites = allProblems.groupBy { it.javaClass }
    LOG.info("Phase 4 (TC output): {} problem types / {} distinct problems", suites.size, allProblems.size)

    for ((problemClass, allProblemsOfClass) in suites) {
      val problemTypeSuite = TeamCityResultPrinter.convertProblemClassNameToSentence(problemClass)
      val testSuiteName = "($problemTypeSuite)"
      LOG.info("  Suite '{}': {} problems", testSuiteName, allProblemsOfClass.size)
      tcLog.testSuiteStarted(testSuiteName).use {
        for ((shortDescription, problemsWithShortDescription) in allProblemsOfClass.groupBy { it.shortDescription }) {
          val testName = "($shortDescription)"
          tcLog.testStarted(testName).use {

            val plugin2Problems = hashMapOf<PluginInfo, MutableList<CompatibilityProblem>>()
            for (problem in problemsWithShortDescription) {
              @Suppress("RemoveExplicitTypeArguments")
              for (plugin in (allProblem2Plugins[problem] ?: emptyList<PluginInfo>())) {
                plugin2Problems.getOrPut(plugin) { arrayListOf() } += problem
              }
            }

            val oldProblemApiUsages = hashSetOf<ApiUsage>()
            for (problem in problemsWithShortDescription) {
              val symbolicReference = getProblemSymbolicReference(problem)
              if (symbolicReference != null && oldApiUsages.containsKey(symbolicReference)) {
                oldProblemApiUsages += oldApiUsages[symbolicReference] ?: emptyList()
              }
            }

            LOG.info("    Test '{}': {} affected plugins", testName, plugin2Problems.size)

            val tDetails = System.currentTimeMillis()
            val testDetails = buildString {
              for ((plugin, problems) in plugin2Problems) {
                val (oldResult, newResult) = pluginToTwoResults[plugin] ?: continue

                if (isNotEmpty()) {
                  appendLine()
                  appendLine()
                }
                appendLine(plugin.getFullPluginCoordinates())

                val latestPluginVerification = if (newTarget is PluginVerificationTarget.IDE) {
                  @Suppress("RemoveExplicitTypeArguments")
                  (newPluginIdToVerifications[plugin.pluginId] ?: emptyList<PluginVerificationResult>()).find {
                    it.plugin != plugin && it.plugin.isCompatibleWith(newTarget.ideVersion)
                  }
                } else {
                  null
                }

                val compatibilityNote = createCompatibilityNote(plugin, baseTarget, newTarget, latestPluginVerification, problems)
                appendLine(compatibilityNote)

                if (newResult.hasDirectMissingMandatoryDependencies) {
                  val missingDependenciesNote = getMissingDependenciesNote(oldResult, newResult)
                  appendLine()
                  appendLine(missingDependenciesNote)
                  appendLine()
                }

                val compatibilityProblems = buildString {
                  for ((index, problem) in problems.withIndex()) {
                    if (problems.size > 1) {
                      append("${index + 1}) ")
                    }
                    appendLine(problem.fullDescription)
                    if (latestPluginVerification != null) {
                      if (latestPluginVerification.isKnownProblem(problem)) {
                        appendLine("This problem also takes place in the newest version of the plugin ${latestPluginVerification.plugin.getFullPluginCoordinates()}")
                      } else {
                        appendLine("This problem does not take place in the newest version of the plugin ${latestPluginVerification.plugin.getFullPluginCoordinates()}")
                      }
                    }
                  }
                }
                appendLine(compatibilityProblems)
              }
            }
            LOG.info("      testDetails: built in {}ms ({} chars)", System.currentTimeMillis() - tDetails, testDetails.length)

            val testMessage = buildString {
              appendLine(shortDescription)
              appendLine("This problem is detected for $newTarget but not for $baseTarget (affects " + "plugin".pluralizeWithNumber(plugin2Problems.size) + ")")
              if (oldProblemApiUsages.isNotEmpty()) {
                appendLine(getOldProblemApiUsagesNote(oldProblemApiUsages))
              } else {
                appendLine(documentationNote)
                appendLine()
              }
            }

            failedTests += TeamCityTest(testSuiteName, testName)
            val tFailed = System.currentTimeMillis()
            tcLog.testFailed(testName, testMessage, testDetails)
            LOG.info("      tcLog.testFailed: {}ms", System.currentTimeMillis() - tFailed)
          }
        }
      }
    }

    val newProblemsCnt = allProblems.distinctBy { it.shortDescription }.size
    val affectedPluginsCnt = allPlugin2Problems.count { (_, problems) -> problems.isNotEmpty() }
    val limitedPluginCoverage = twoTargetsVerificationResults.limitedPluginCoverage
    if (newProblemsCnt > 0) {
      val coverage = if (limitedPluginCoverage) " (limited)" else ""
      val problems = "problem".pluralize(newProblemsCnt)
      val affectedPlugins = "plugin".pluralizeWithNumber(affectedPluginsCnt)
      tcLog.buildStatusFailure("$newProblemsCnt new $problems$coverage detected in $newTarget compared to $baseTarget (affecting $affectedPlugins)")
    } else {
      val summary = if (limitedPluginCoverage) "No new problems (limited)" else "No new compatibility problems"
      tcLog.buildStatusSuccess("$summary found in $newTarget compared to $baseTarget")
    }

    return TeamCityHistory(failedTests)
  }

  private fun getOldProblemApiUsagesNote(oldProblemApiUsages: Set<ApiUsage>): String {
    if (oldProblemApiUsages.isEmpty()) {
      return ""
    }
    val apiLocation = oldProblemApiUsages.first().apiElement.presentableLocation
    return buildString {
      val experimentalApiUsage = oldProblemApiUsages.filterIsInstance<ExperimentalApiUsage>().firstOrNull()
      if (experimentalApiUsage != null) {
        appendLine("$apiLocation was marked @ApiStatus.Experimental so changes must be expected by external plugins. ")
        appendLine("And yet we want to keep track of breaking experimental API changes. You can mute this test on TeamCity with a comment 'Experimental API change'.")
        appendLine()
      }

      val internalApiUsage = oldProblemApiUsages.filterIsInstance<InternalApiUsage>().firstOrNull()
      if (internalApiUsage != null) {
        appendLine("$apiLocation was marked @ApiStatus.Internal or @IntellijInternalApi so external plugins must not use it. ")
        appendLine("And yet we want to keep track of breaking internal API changes. You can mute this test on TeamCity with a comment 'Internal API change'.")
        appendLine()
      }

      val deprecatedApiUsage = oldProblemApiUsages.filterIsInstance<DeprecatedApiUsage>().firstOrNull()
      if (deprecatedApiUsage != null) {
        append(deprecatedApiUsage.apiElement.presentableLocation)
        append(" was deprecated")
        val deprecationInfo = deprecatedApiUsage.deprecationInfo
        if (deprecationInfo.forRemoval) {
          append(" and scheduled for removal")
          if (deprecationInfo.untilVersion != null) {
            append(" in ${deprecationInfo.untilVersion}")
          }
        }
        appendLine()
        appendLine("If this change was planned, mute the test with a comment 'Planned removal of deprecated API'. We would like to keep such changes visible.")
        appendLine(
          "If this change was accidental, consider reverting the change until the removal time comes and plugins migrate to new API. " +
            "Also consider documenting this change on https://plugins.jetbrains.com/docs/intellij/api-changes-list.html. "
        )
        appendLine()
      }
    }
  }

  private fun getProblemSymbolicReference(problem: CompatibilityProblem): SymbolicReference? =
    when (problem) {
      is ClassNotFoundProblem -> problem.unresolved
      is MethodNotFoundProblem -> problem.unresolvedMethod
      is FieldNotFoundProblem -> problem.unresolvedField
      is IllegalClassAccessProblem -> problem.unavailableClass.toReference()
      is IllegalMethodAccessProblem -> problem.bytecodeMethodReference
      is IllegalFieldAccessProblem -> problem.fieldBytecodeReference
      is AbstractClassInstantiationProblem -> problem.abstractClass.toReference()
      is AbstractMethodInvocationProblem -> problem.bytecodeMethodReference
      is ChangeFinalFieldProblem -> problem.fieldReference
      is InheritFromFinalClassProblem -> problem.finalClass.toReference()
      is InstanceAccessOfStaticFieldProblem -> problem.fieldReference
      is InterfaceInstantiationProblem -> problem.interfaze.toReference()
      is InvokeClassMethodOnInterfaceProblem -> problem.methodReference
      is InvokeInstanceInstructionOnStaticMethodProblem -> problem.methodReference
      is InvokeInterfaceOnPrivateMethodProblem -> problem.methodReference
      is InvokeStaticOnInstanceMethodProblem -> problem.methodReference
      is MethodNotImplementedProblem -> problem.abstractMethod.toReference()
      is MultipleDefaultImplementationsProblem -> problem.methodReference
      is OverridingFinalMethodProblem -> problem.finalMethod.toReference()
      is StaticAccessOfInstanceFieldProblem -> problem.fieldReference
      is SuperClassBecameInterfaceProblem -> problem.interfaze.toReference()
      is SuperInterfaceBecameClassProblem -> problem.clazz.toReference()
      else -> null
    }

  private val documentationNote: String
    get() = """
      Please try fixing the compatibility problem by keeping the old API as deprecated.
      The article https://youtrack.jetbrains.com/articles/IJPL-A-307 describes how to keep API compatible for the most
      common kinds of changes.
      Only if it's really hard to keep compatibility, document the incompatible change as described in 
      the 'API Evolution Guide' available at https://youtrack.jetbrains.com/articles/IJPL-A-123.      
      
      If the problem is documented, it will be ignored by Plugin Verifier on the next verification run. Note that TeamCity investigation may not disappear immediately.
      If an investigation is not closed automatically, mark the investigation as "Fixed" manually. 
    """.trimIndent()

  private fun createCompatibilityNote(
    plugin: PluginInfo,
    baseTarget: PluginVerificationTarget,
    newTarget: PluginVerificationTarget,
    latestPluginVerification: PluginVerificationResult?,
    problems: Collection<CompatibilityProblem>
  ): String = buildString {
    if (baseTarget is PluginVerificationTarget.IDE
      && newTarget is PluginVerificationTarget.IDE
      && !plugin.isCompatibleWith(newTarget.ideVersion)
    ) {
      appendLine(
        "Note that compatibility range ${plugin.presentableSinceUntilRange} " +
          "of plugin ${plugin.presentableName} does not include ${newTarget.ideVersion}."
      )
      if (latestPluginVerification != null) {
        appendLine(
          "We have also verified the newest plugin version ${latestPluginVerification.plugin.presentableName} " +
            "whose compatibility range ${latestPluginVerification.plugin.presentableSinceUntilRange} includes ${newTarget.ideVersion}. "
        )
        val latestVersionSameProblemsCount = problems.count { latestPluginVerification.isKnownProblem(it) }
        if (latestVersionSameProblemsCount > 0) {
          appendLine(
            "The newest version ${latestPluginVerification.plugin.version} has $latestVersionSameProblemsCount/${problems.size} same " + "problem".pluralize(latestVersionSameProblemsCount) + " " +
              "and thus it has also been affected by this breaking change."
          )
        } else {
          appendLine("The newest version ${latestPluginVerification.plugin.version} has none of the problems of the old version and thus it may be considered unaffected by this breaking change.")
        }
      } else {
        appendLine("There are no newer versions of the plugin for ${newTarget.ideVersion}. ")
      }
    }
  }

  private fun PluginInfo.getFullPluginCoordinates(): String {
    val browserUrl = (this as? Browseable)?.browserUrl?.let { " $it" }.orEmpty()
    val updateId = (this as? UpdateInfo)?.updateId?.let { " (#$it)" }.orEmpty()
    return "$pluginId:$version$updateId$browserUrl"
  }

  private fun ResolvedDependenciesGraph.getResolvedDependency(dependency: ResolvedPluginDependency) =
    edges.find { it.dependency == dependency }?.to

  private fun PluginVerificationResult.getResolvedDependency(dependency: ResolvedPluginDependency) =
    (this as? PluginVerificationResult.Verified)?.dependenciesGraph?.getResolvedDependency(dependency)

  private fun getMissingDependenciesNote(
    baseResult: PluginVerificationResult.Verified,
    newResult: PluginVerificationResult.Verified
  ): String = buildString {
    appendLine("Note: some problems might have been caused by missing dependencies: [")
    for ((dependency, missingReason) in newResult.directMissingMandatoryDependencies) {
      append("    $dependency: $missingReason")

      val baseResolvedDependency = baseResult.getResolvedDependency(dependency)
      if (baseResolvedDependency != null) {
        append(" (when ${baseResult.verificationTarget} was checked, $baseResolvedDependency was used)")
      } else {
        val baseMissingDep = baseResult.directMissingMandatoryDependencies.find { it.dependency == dependency }
        if (baseMissingDep != null) {
          append(" (it was also missing when we checked ${baseResult.verificationTarget} ")
          if (missingReason == baseMissingDep.missingReason) {
            append("by the same reason)")
          } else {
            append("by the following reason: ${baseMissingDep.missingReason})")
          }
        }
      }
      appendLine()
    }
    appendLine("]")
  }

}

private fun TwoTargetsVerificationResults.getPluginToTwoResults(): Map<PluginInfo, TwoResults> {
  val basePlugin2Result = baseResults.associateBy { it.plugin }
  val newPlugin2Result = newResults.associateBy { it.plugin }

  LOG.info("getPluginToTwoResults: comparing {} base / {} new plugin results", basePlugin2Result.size, newPlugin2Result.size)
  val t0 = System.currentTimeMillis()

  val resultsComparisons = hashMapOf<PluginInfo, TwoResults>()

  for ((plugin, baseResult) in basePlugin2Result) {
    val newResult = newPlugin2Result[plugin]
    if (baseResult is PluginVerificationResult.Verified && newResult is PluginVerificationResult.Verified) {
      val tFilter = System.currentTimeMillis()
      val newProblems = newResult.compatibilityProblems.filterNotTo(hashSetOf()) { baseResult.isKnownProblem(it) }
      val filterMs = System.currentTimeMillis() - tFilter
      if (filterMs > 100) {
        LOG.info(
          "  isKnownProblem filter for {}: {}ms  (new={} base={} newProblems={})",
          plugin.pluginId, filterMs,
          newResult.compatibilityProblems.size,
          baseResult.compatibilityProblems.size,
          newProblems.size
        )
      }
      resultsComparisons[plugin] = TwoResults(baseResult, newResult, newProblems)
    }
  }

  val totalNewProblems = resultsComparisons.values.sumOf { it.newProblems.size }
  LOG.info("getPluginToTwoResults: done in {}ms — {} pairs, {} total new problems", System.currentTimeMillis() - t0, resultsComparisons.size, totalNewProblems)
  return resultsComparisons
}

private data class TwoResults(
  val oldResult: PluginVerificationResult.Verified,
  val newResult: PluginVerificationResult.Verified,
  val newProblems: Set<CompatibilityProblem>
) {
  init {
    check(oldResult.plugin == newResult.plugin)
  }
}

/**
 * Determines whether the [problem] is known to this verification result.
 */
private fun PluginVerificationResult.isKnownProblem(problem: CompatibilityProblem): Boolean {
  val knownProblems = (this as? PluginVerificationResult.Verified)?.compatibilityProblems ?: return false
  if (problem in knownProblems) {
    return true
  }

  return when (problem) {
    is ClassNotFoundProblem -> {
      knownProblems.any { it is PackageNotFoundProblem && problem in it.classNotFoundProblems }
    }
    is PackageNotFoundProblem -> {
      problem.classNotFoundProblems.all { classNotFoundProblem ->
        isKnownProblem(classNotFoundProblem)
      }
    }
    is MethodNotFoundProblem -> {
      /*
      Problem "Method is not accessible" changed to "Method is not found":
      It is the case when, for example, the private method was removed.
      The plugins invoking the private method had been already broken, so deletion
      of the method doesn't lead to "new" API breakages.
      */
      knownProblems.any { it is IllegalMethodAccessProblem && it.bytecodeMethodReference == problem.unresolvedMethod }
    }
    is IllegalMethodAccessProblem -> {
      /*
      Problem "Method is not found" changed to "Method is not accessible":
      It is the case when, for example, the method was removed, and then re-added with weaker access modifier.
      The plugins invoking the missing method will fail with "Access Error",
      so this is not the "new" API breakage.
      */
      knownProblems.any { it is MethodNotFoundProblem && it.unresolvedMethod == problem.bytecodeMethodReference } ||
        knownProblems.any { it is IllegalMethodAccessProblem && it.bytecodeMethodReference == problem.bytecodeMethodReference }
    }
    is IllegalFieldAccessProblem -> {
      /*
      Problem "Field is not found" changed to "Field is not accessible":
      This is similar to the method's case.
       */
      knownProblems.any { it is FieldNotFoundProblem && it.unresolvedField == problem.fieldBytecodeReference } ||
        knownProblems.any { it is IllegalFieldAccessProblem && it.fieldBytecodeReference == problem.fieldBytecodeReference }
    }
    is FieldNotFoundProblem -> {
      /*
      Problem "Field is not accessible" changed to "Field is not found"
      This is similar to deletion of a inaccessible method.
       */
      knownProblems.any { it is IllegalFieldAccessProblem && it.fieldBytecodeReference == problem.unresolvedField }
    }
    else -> false
  }
}
