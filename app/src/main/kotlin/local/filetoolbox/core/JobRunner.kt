package local.filetoolbox.core

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class JobSpec(
    val title: String,
    val inputs: List<Uri>,
    val steps: List<JobStep>,
    val changesOriginals: Boolean = false,
    val undo: () -> JobSpec? = { null },
)

class JobStep(val label: String, val work: suspend JobScope.() -> Unit)

interface JobScope {
    val context: Context

    fun progress(fraction: Float)

    fun tempFile(suffix: String): File

    suspend fun save(
        name: String,
        mimeType: String,
        write: suspend (OutputStream) -> Unit,
    ): OutputFile

    fun addResult(output: OutputFile)
}

enum class JobStatus { RUNNING, DONE, FAILED, CANCELLED }

data class ToolJob(
    val title: String,
    val totalSteps: Int,
    val changesOriginals: Boolean,
    val status: JobStatus = JobStatus.RUNNING,
    val stepIndex: Int = 0,
    val stepLabel: String = "",
    val stepProgress: Float = 0f,
    val outputs: List<OutputFile> = emptyList(),
    val errors: List<String> = emptyList(),
    val undo: JobSpec? = null,
) {
    val isRunning: Boolean get() = status == JobStatus.RUNNING
    val progress: Float
        get() = if (totalSteps == 0) 0f else (stepIndex + stepProgress) / totalSteps
}

class JobRunner(private val context: Context, private val store: OutputStore) {
    val workDir = File(context.cacheDir, "work")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    private val _job = MutableStateFlow<ToolJob?>(null)
    val job: StateFlow<ToolJob?> = _job.asStateFlow()

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    fun start(spec: JobSpec) {
        if (_job.value?.isRunning == true) return
        _job.value = ToolJob(spec.title, spec.steps.size, spec.changesOriginals)
        work = scope.launch(start = CoroutineStart.ATOMIC) { runSteps(spec) }
        JobService.start(context, spec.inputs)
    }

    fun cancel() {
        work?.cancel()
    }

    fun dismiss() {
        _job.update { if (it?.isRunning == true) it else null }
    }

    private suspend fun runSteps(spec: JobSpec) {
        val status = try {
            var failures = 0
            for ((index, step) in spec.steps.withIndex()) {
                currentCoroutineContext().ensureActive()
                change { it.copy(stepIndex = index, stepLabel = step.label, stepProgress = 0f) }
                val stepScope = StepScope()
                try {
                    step.work(stepScope)
                } catch (t: Throwable) {
                    currentCoroutineContext().ensureActive()
                    failures++
                    change { it.copy(errors = it.errors + "${step.label}: ${describe(t)}") }
                } finally {
                    stepScope.deleteTempFiles()
                }
            }
            if (failures > 0 && failures == spec.steps.size) JobStatus.FAILED else JobStatus.DONE
        } catch (e: CancellationException) {
            JobStatus.CANCELLED
        }
        val undo = spec.undo()
        change { it.copy(status = status, undo = undo) }
    }

    private fun change(edit: (ToolJob) -> ToolJob) {
        _job.update { job -> job?.let(edit) }
    }

    private fun describe(t: Throwable): String = when (t) {
        is OutOfMemoryError -> "Too large for this phone's memory"
        is FileNotFoundException, is SecurityException -> "Couldn't open the file"
        else -> t.message ?: "Something went wrong"
    }

    private inner class StepScope : JobScope {
        private val tempFiles = mutableListOf<File>()
        private var lastProgress = 0f

        override val context: Context get() = this@JobRunner.context

        override fun progress(fraction: Float) {
            val value = fraction.coerceIn(0f, 1f)
            if (value - lastProgress < 0.01f && value < 1f) return
            lastProgress = value
            change { it.copy(stepProgress = value) }
        }

        override fun tempFile(suffix: String): File {
            workDir.mkdirs()
            return File.createTempFile("work", suffix, workDir).also { tempFiles += it }
        }

        override suspend fun save(
            name: String,
            mimeType: String,
            write: suspend (OutputStream) -> Unit,
        ): OutputFile = store.save(name, mimeType, write).also { addResult(it) }

        override fun addResult(output: OutputFile) {
            change { it.copy(outputs = it.outputs + output) }
        }

        fun deleteTempFiles() {
            tempFiles.forEach { it.delete() }
        }
    }
}
