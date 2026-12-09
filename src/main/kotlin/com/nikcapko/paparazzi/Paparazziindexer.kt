package com.nikcapko.paparazzi

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import java.nio.file.Path
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

// ---------------------------------------------------------------------------
// Быстрая проверка: файл вообще может содержать Paparazzi-тесты.
// Точная проверка (наследование базового класса) делается по PSI.
// ---------------------------------------------------------------------------

private fun VirtualFile.isPaparazziTestCandidate(): Boolean =
    extension == "kt" && (name.endsWith("Test.kt") || name.endsWith("Tests.kt"))

// ---------------------------------------------------------------------------
// Запуск при старте проекта
// ---------------------------------------------------------------------------

class PaparazziStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        // Полный скан при старте НЕ выполняем: на крупных Android-проектах он
        // пытался читать индексы, пока IDE их ещё строила, и подвешивал проект.
        //
        // Вместо этого:
        //  - первичная индексация запускается лениво, при открытии Tool Window;
        //  - дальше список обновляется инкрементально по событиям VFS.
        project.messageBus.connect(project).subscribe(
            VirtualFileManager.VFS_CHANGES,
            object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    handleVfsEvents(project, events)
                }
            }
        )
    }

    private fun handleVfsEvents(project: Project, events: List<VFileEvent>) {
        if (project.isDisposed) return

        // Пока IDE строит индексы, события можно игнорировать: первичный скан
        // всё равно выполнится целиком после перехода в smart mode.
        if (DumbService.isDumb(project)) return

        val service = PaparazziIndexService.getInstance(project)

        // Пока тестов нет, поддерживать нечего: первичная индексация запустится
        // лениво при открытии Tool Window (или уже идёт прямо сейчас).
        if (!service.isIndexing() &&
            project.getService(PaparazziTestRegistry::class.java).allTests.isEmpty()
        ) {
            return
        }
        val changedFiles = mutableSetOf<VirtualFile>()
        var fullRescan = false

        for (event in events) {
            val file = event.file ?: continue
            if (!isTestKotlinFile(file)) continue

            when (event) {
                // Содержимое или новый файл — достаточно переиндексировать один файл
                is VFileContentChangeEvent, is VFileCreateEvent -> {
                    if (!file.isDirectory) changedFiles.add(file)
                }

                // Удаление / переименование / перемещение — связи могли сломаться,
                // переиндексируем проект целиком (в фоне и с debounce)
                else -> fullRescan = true
            }

            if (fullRescan) break
        }

        when {
            fullRescan -> service.scheduleReindex()
            changedFiles.isNotEmpty() -> service.scheduleReindex(changedFiles)
        }
    }

    private fun isTestKotlinFile(file: VirtualFile): Boolean = file.isPaparazziTestCandidate()
}

// ---------------------------------------------------------------------------
// Сервис индексации (project-level): дебаунс, ожидание smart mode, отмена
// ---------------------------------------------------------------------------

@Service(Service.Level.PROJECT)
class PaparazziIndexService(private val project: Project) : Disposable {

    private val executor = AppExecutorUtil.createBoundedScheduledExecutorService("PaparazziIndexer", 1)
    private val lock = Any()

    private var pendingTask: ScheduledFuture<*>? = null
    private var pendingFullRescan = false
    private val pendingFiles = mutableSetOf<VirtualFile>()

    @Volatile
    private var indexing = false

    /**
     * Плановая (фоновая) переиндексация всего проекта без прогресс-бара.
     * Используется при удалении/переименовании файлов.
     */
    fun scheduleReindex() {
        synchronized(lock) { pendingFullRescan = true }
        scheduleDelayed()
    }

    /**
     * Плановая (фоновая) переиндексация отдельных файлов без прогресс-бара.
     * Используется при изменении содержимого тестовых файлов.
     */
    fun scheduleReindex(files: Collection<VirtualFile>) {
        if (files.isEmpty()) return
        synchronized(lock) { pendingFiles.addAll(files) }
        scheduleDelayed()
    }

    /**
     * Полная переиндексация с видимым прогресс-баром.
     * Вызывается вручную (Refresh) или при первом открытии Tool Window.
     */
    fun reindexNow() {
        if (project.isDisposed) return

        // Tool Window может быть восстановлен при старте IDE — не лезем в индексы,
        // пока платформа их ещё строит.
        if (DumbService.isDumb(project)) {
            LOG.info("Paparazzi indexing deferred until smart mode")
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                DumbService.getInstance(project).smartInvokeLater { reindexNow() }
            }
            return
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project, "Indexing Paparazzi Tests", true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                // Выполняем скан в том же однопоточном executor-е, что и фоновые
                // переиндексации, чтобы они не шли параллельно друг с другом.
                try {
                    executor.submit { runIndexing(indicator, full = true, files = emptySet()) }.get()
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: java.util.concurrent.ExecutionException) {
                    val cause = e.cause
                    if (cause is IndexNotReadyException) {
                        // Индексы инвалидировались прямо во время скана — вернём задачу
                        // в очередь с задержкой и повторим уже в фоне.
                        LOG.info("Paparazzi indexing skipped: indexes are not ready")
                        restorePending(fullRescan = true, files = emptySet())
                    } else {
                        LOG.error("Paparazzi indexing failed", cause)
                    }
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    // Проект закрывается
                }
            }
        })
    }

    fun isIndexing(): Boolean = indexing

    private fun runIndexing(indicator: ProgressIndicator, full: Boolean, files: Set<VirtualFile>) {
        indexing = true
        try {
            LOG.info("Paparazzi indexing started (full=$full, files=${files.size})")
            if (full) {
                PaparazziIndexer.reindexWithProgress(project, indicator)
            } else {
                PaparazziIndexer.reindexFilesWithProgress(project, files, indicator)
            }
        } finally {
            indexing = false
            LOG.info("Paparazzi indexing finished")
        }
    }

    private fun scheduleDelayed(delayMs: Long = DEBOUNCE_MS) {
        if (project.isDisposed) return

        synchronized(lock) {
            pendingTask?.cancel(false)
            pendingTask = executor.schedule({ runWhenSmart() }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun runWhenSmart() {
        if (project.isDisposed) return

        if (DumbService.isDumb(project)) {
            // IDE ещё индексирует проект — ждём smart mode и пробуем снова.
            // Это ключевое отличие от старой версии, которая лезла в индексы
            // прямо во время индексации IDE.
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                DumbService.getInstance(project).smartInvokeLater { scheduleDelayed() }
            }
            return
        }

        val fullRescan: Boolean
        val files: Set<VirtualFile>
        synchronized(lock) {
            fullRescan = pendingFullRescan
            files = pendingFiles.toSet()
            pendingFullRescan = false
            pendingFiles.clear()
        }

        if (!fullRescan && files.isEmpty()) return

        // Фоновый скан выполняется синхронно в однопоточном executor-е:
        // следующая задача встанет в очередь и не будет выполняться параллельно.
        try {
            runIndexing(ProgressIndicatorBase(), fullRescan, files)
        } catch (e: IndexNotReadyException) {
            // Индексы успели инвалидироваться между проверкой и запросом — повторим позже
            LOG.info("Paparazzi indexing skipped: indexes are not ready")
            restorePending(fullRescan, files)
        } catch (e: Exception) {
            LOG.error("Paparazzi background indexing failed", e)
        }
    }

    private fun restorePending(fullRescan: Boolean, files: Set<VirtualFile>) {
        synchronized(lock) {
            if (fullRescan) pendingFullRescan = true else pendingFiles.addAll(files)
        }
        scheduleDelayed(RETRY_MS)
    }

    override fun dispose() {
        synchronized(lock) {
            pendingTask?.cancel(true)
            pendingTask = null
            pendingFiles.clear()
            pendingFullRescan = false
        }
        executor.shutdownNow()
    }

    companion object {
        private const val DEBOUNCE_MS = 500L
        private const val RETRY_MS = 1_000L

        private val LOG = Logger.getInstance(PaparazziIndexService::class.java)

        fun getInstance(project: Project): PaparazziIndexService =
            project.getService(PaparazziIndexService::class.java)
    }
}

// ---------------------------------------------------------------------------
// Сам индексер
// ---------------------------------------------------------------------------

object PaparazziIndexer {

    private val LOG = Logger.getInstance(PaparazziIndexer::class.java)

    /**
     * Полная переиндексация проекта.
     */
    fun reindexWithProgress(project: Project, indicator: ProgressIndicator) {
        indicator.isIndeterminate = false
        indicator.text = "Preparing to scan..."

        val candidates = ReadAction.compute<List<VirtualFile>, Exception> {
            collectTestKtFiles(project)
        }

        val total = candidates.size.coerceAtLeast(1)
        val result = mutableListOf<PaparazziTest>()

        candidates.forEachIndexed { index, vFile ->
            ProgressManager.checkCanceled()
            if (indicator.isCanceled) return

            indicator.text = "Scanning: ${vFile.name}"
            indicator.fraction = (index + 1).toDouble() / total

            result += indexFile(project, vFile)
        }

        // Если задачу не отменили, обновляем UI на главном потоке (EDT)
        if (!indicator.isCanceled) {
            LOG.info("Paparazzi indexing: found ${result.size} tests")
            if (result.isEmpty() && candidates.isNotEmpty()) {
                LOG.info(
                    "Paparazzi indexing: no tests found, scanned files: " +
                        candidates.take(10).joinToString { it.path }
                )
            }
            publishUpdate(project) { registry ->
                registry.update(result)
            }
        }
    }

    /**
     * Инкрементальная переиндексация отдельных файлов.
     */
    fun reindexFilesWithProgress(
        project: Project,
        files: Collection<VirtualFile>,
        indicator: ProgressIndicator,
    ) {
        indicator.isIndeterminate = false

        val total = files.size.coerceAtLeast(1)
        val updates = mutableMapOf<Path, List<PaparazziTest>>()

        files.forEachIndexed { index, file ->
            ProgressManager.checkCanceled()
            if (indicator.isCanceled) return

            indicator.text = "Scanning: ${file.name}"
            indicator.fraction = (index + 1).toDouble() / total

            if (!file.isValid || !file.isPaparazziTestCandidate()) return@forEachIndexed
            val path = runCatching { file.toNioPath() }.getOrNull() ?: return@forEachIndexed

            updates[path] = indexFile(project, file)
        }

        if (!indicator.isCanceled && updates.isNotEmpty()) {
            publishUpdate(project) { registry ->
                registry.updateTestsFromFiles(updates)
            }
        }
    }

    /**
     * Извлекает тесты из одного файла.
     * Вызывается синхронно: один короткий ReadAction на файл,
     * а не один общий ReadAction на весь проект.
     */
    private fun indexFile(project: Project, vFile: VirtualFile): List<PaparazziTest> {
        return ReadAction.compute<List<PaparazziTest>, Exception> {
            val psi = PsiManager.getInstance(project).findFile(vFile)
            if (psi == null) emptyList() else extractTestsFromFile(psi)
        }
    }

    /**
     * Список файлов-кандидатов: Kotlin-файлы в content проекта.
     * Один запрос к индексу вместо повторного обхода каждого модуля.
     *
     * Важно: НЕ фильтруем по test source roots. В runIde/обычной IDEA
     * Android-модули могут быть не импортированы, и `src/test` не считается
     * тестовыми исходниками — тогда настоящие тесты терялись. Точную проверку
     * (наследование базового класса) делаем по PSI.
     */
    private fun collectTestKtFiles(project: Project): List<VirtualFile> {
        val fileIndex = ProjectFileIndex.getInstance(project)
        val scope = GlobalSearchScope.projectScope(project)

        val candidates = FilenameIndex.getAllFilesByExt(project, "kt", scope)
            .asSequence()
            .filter { it.isPaparazziTestCandidate() }
            .toList()

        val contentFiles = candidates.filter { fileIndex.isInContent(it) }
        val testFiles = contentFiles.filter { fileIndex.isInTestSourceContent(it) }

        LOG.info(
            "Paparazzi indexing: candidates=${candidates.size}, " +
                "content=${contentFiles.size}, testSources=${testFiles.size}"
        )
        return contentFiles
    }

    private fun publishUpdate(project: Project, action: (PaparazziTestRegistry) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            action(project.getService(PaparazziTestRegistry::class.java))
        }
    }

    /**
     * Извлекаем PaparazziTest из одного KtFile
     */
    private fun extractTestsFromFile(ktFile: PsiFile): List<PaparazziTest> {
        if (ktFile !is KtFile) return emptyList()
        val result = mutableListOf<PaparazziTest>()

        ktFile.declarations.filterIsInstance<KtClass>().forEach { ktClass ->
            if (!hasPaparazziFieldKt(ktClass)) return@forEach

            val psiFile = ktClass.containingFile
            val document = PsiDocumentManager.getInstance(ktFile.project).getDocument(psiFile)

            ktClass.declarations
                .filterIsInstance<KtNamedFunction>()
                .filter { it.hasTestAnnotation() }
                .forEach { function ->
                    val lineNumber = document?.getLineNumber(function.textOffset)?.plus(1) ?: 0
                    result += PaparazziTest(
                        fqClassName = ktClass.fqName?.asString() ?: ktClass.name ?: "Unknown",
                        methodName = function.name ?: "unknown",
                        gradleModulePath = resolveGradleModulePath(ktClass),
                        sourceFile = psiFile.virtualFile?.toNioPath() ?: java.nio.file.Paths.get(""),
                        lineNumber = lineNumber,
                        useParametrized = ktClass.annotationEntries.firstOrNull()?.text?.contains("Parameterized")
                            ?: false
                    )
                }
        }

        return result
    }

    private fun KtNamedFunction.hasTestAnnotation(): Boolean =
        annotationEntries.any { it.shortName?.asString() == "Test" }

    private fun hasPaparazziFieldKt(ktClass: KtClass): Boolean {
        return ktClass.superTypeListEntries.any { entry ->
            entry.typeAsUserType?.referencedName == "PaparazziBaseTest" ||
            entry.typeAsUserType?.referencedName == "BaseScreenshotTest" ||
            entry.typeAsUserType?.referencedName == "ScreenshotTest"
        }
    }

    private fun resolveGradleModulePath(ktClass: KtClass): String {
        val projectRoot = ktClass.project.basePath ?: return ":"
        val virtualFile = ktClass.containingFile.virtualFile ?: return ":"
        var dir = virtualFile.parent
        while (dir != null && dir.path != projectRoot) {
            if (dir.findChild("build.gradle.kts") != null || dir.findChild("build.gradle") != null) {
                val relative = dir.path.removePrefix(projectRoot).replace('/', ':')
                return if (relative.startsWith(":")) relative else ":$relative"
            }
            dir = dir.parent
        }
        return ":"
    }
}
