package com.nikcapko.paparazzi

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import java.awt.Container
import javax.swing.tree.DefaultMutableTreeNode

// ---------------------------------------------------------------------------
// Базовый класс: достаёт выбранные тесты из Tool Window
// ---------------------------------------------------------------------------

abstract class BasePaparazziAction : AnAction() {

    protected fun selectedTests(e: AnActionEvent): List<PaparazziTest> {
        // Сначала пробуем получить через DataKey (для контекстного меню)
        val fromDataKey = e.getData(PaparazziDataKeys.SELECTED_TESTS)
        if (!fromDataKey.isNullOrEmpty()) return fromDataKey

        // Fallback: ищем Tree в компонентах (для toolbar)
        val contextComponent = e.getData(PlatformDataKeys.CONTEXT_COMPONENT) as? Container ?: return emptyList()
        val tree = findTree(contextComponent) ?: return emptyList()

        return tree.selectionPaths
            ?.mapNotNull { path ->
                (path.lastPathComponent as? DefaultMutableTreeNode)
                    ?.userObject as? PaparazziTest
            }
            ?: emptyList()
    }

    private fun findTree(container: Container?): Tree? {
        container ?: return null
        // Контекстным компонентом для toolbar может быть само дерево
        if (container is Tree) return container
        for (comp in container.components) {
            if (comp is Tree) return comp
            if (comp is Container) {
                val found = findTree(comp)
                if (found != null) return found
            }
        }
        return null
    }
}

// ---------------------------------------------------------------------------
// Запустить выбранный тест
// ---------------------------------------------------------------------------

class RunSelectedTestAction : BasePaparazziAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val tests = selectedTests(e)
        if (tests.isEmpty()) return
        PaparazziGradleRunner.runTests(project, tests)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = selectedTests(e).isNotEmpty()
    }
}

// ---------------------------------------------------------------------------
// Запустить все тесты
// ---------------------------------------------------------------------------

class RunAllTestsAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PaparazziGradleRunner.runAll(project)
    }

    override fun update(e: AnActionEvent) {
        val registry = e.project?.getService(PaparazziTestRegistry::class.java)
        e.presentation.isEnabled = (registry?.allTests?.isNotEmpty()) == true
    }
}

// ---------------------------------------------------------------------------
// Re-record: перезаписать эталонные снимки
// ---------------------------------------------------------------------------

class ReRecordAction : BasePaparazziAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        // Перезаписываем только явно выбранные тесты.
        // Никакого фолбэка на «все тесты модуля» — иначе одно нажатие
        // перезаписывает эталоны всего модуля.
        val tests = selectedTests(e)
        if (tests.isEmpty()) return
        PaparazziGradleRunner.reRecord(project, tests)
    }

    override fun update(e: AnActionEvent) {
        // Доступно только когда выбран хотя бы один тест в дереве
        e.presentation.isEnabled = selectedTests(e).isNotEmpty()
    }
}

// ---------------------------------------------------------------------------
// Переиндексировать тесты вручную
// ---------------------------------------------------------------------------

class RefreshTestsAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        PaparazziIndexService.getInstance(project).reindexNow()
    }
}

// ---------------------------------------------------------------------------
// Развернуть все узлы дерева
// ---------------------------------------------------------------------------
class ExpandAllTestsAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        // Напрямую запрашиваем Tree через DataKey
        val tree = e.getData(PaparazziDataKeys.TREE) as? Tree ?: return
        TreeUtil.expandAll(tree)
    }

    override fun update(e: AnActionEvent) {
        // Активна, только если Tree доступен в контексте
        e.presentation.isEnabled = e.getData(PaparazziDataKeys.TREE) != null
    }
}

// ---------------------------------------------------------------------------
// Свернуть все узлы дерева
// ---------------------------------------------------------------------------
class CollapseAllTestsAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val tree = e.getData(PaparazziDataKeys.TREE) as? Tree ?: return
        TreeUtil.collapseAll(tree, 1) // Сворачиваем все, кроме корня (уровень 1)
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.getData(PaparazziDataKeys.TREE) != null
    }
}