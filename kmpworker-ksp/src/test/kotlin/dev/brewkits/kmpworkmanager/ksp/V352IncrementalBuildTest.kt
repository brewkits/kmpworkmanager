package dev.brewkits.kmpworkmanager.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.Test
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * After a change of one worker, KSP shows the processor only that file and those which the factory was said
 * to depend on. It was said to depend on none, so all other workers were missing from the factory until the
 * next clean build. KSP itself is not run incrementally here, only what it is told is checked.
 */
@OptIn(ExperimentalCompilerApi::class)
class V352IncrementalBuildTest {
    private val sources = mutableMapOf<String, Set<String>>()
    private val isAggregating = mutableListOf<Boolean>()

    private inner class Recorder(private val real: CodeGenerator) : CodeGenerator by real {
        override fun createNewFile(
            dependencies: Dependencies,
            packageName: String,
            fileName: String,
            extensionName: String
        ): OutputStream {
            sources[fileName] = dependencies.originatingFiles.map { it.fileName }.toSet()
            isAggregating += dependencies.aggregating
            return real.createNewFile(dependencies, packageName, fileName, extensionName)
        }
    }

    private fun worker(name: String, type: String) = SourceFile.kotlin(
        "$name.kt",
        """
        import dev.brewkits.kmpworkmanager.annotations.Worker
        @Worker("$name") class $name : $type
        """.trimIndent()
    )

    @Test
    fun eachFactoryDependsOnAllItsWorkers() {
        val android = "dev.brewkits.kmpworkmanager.background.domain.AndroidWorker"
        val ios = "dev.brewkits.kmpworkmanager.background.data.IosWorker"
        val result = KotlinCompilation().apply {
            this.sources = listOf(
                SourceFile.kotlin(
                    "Annotation.kt",
                    """
                    package dev.brewkits.kmpworkmanager.annotations
                    annotation class Worker(val name: String = "", val aliases: Array<String> = [])
                    """.trimIndent()
                ),
                SourceFile.kotlin(
                    "Android.kt",
                    """
                    package dev.brewkits.kmpworkmanager.background.domain
                    interface AndroidWorker
                    interface AndroidWorkerFactory { fun createWorker(workerClassName: String): AndroidWorker? }
                    """.trimIndent()
                ),
                SourceFile.kotlin(
                    "Ios.kt",
                    """
                    package dev.brewkits.kmpworkmanager.background.data
                    interface IosWorker
                    interface IosWorkerFactory { fun createWorker(workerClassName: String): IosWorker? }
                    """.trimIndent()
                ),
                worker("A", android), worker("B", android), worker("C", ios), worker("D", ios)
            )
            languageVersion = "2.1"
            inheritClassPath = true
            configureKsp(useKsp2 = true) {
                symbolProcessorProviders += SymbolProcessorProvider { WorkerProcessor(Recorder(it.codeGenerator), it.logger) }
                incremental = false
                withCompilation = true
            }
        }.compile()

        assertEquals(KotlinCompilation.ExitCode.OK, result.exitCode, result.messages)
        val greetings = result.messages.lines().filter { "WorkerProcessor KSP is executing" in it }
        assertFalse(greetings.any { it.startsWith("w:") }, "no warning in every build")
        assertEquals(setOf("A.kt", "B.kt"), sources["AndroidWorkerFactoryGenerated"])
        assertEquals(setOf("C.kt", "D.kt"), sources["IosWorkerFactoryGenerated"])
        assertEquals(listOf(true, true), isAggregating)
    }
}
