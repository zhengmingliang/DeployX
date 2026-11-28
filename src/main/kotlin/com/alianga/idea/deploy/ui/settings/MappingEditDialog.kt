package com.alianga.idea.deploy.ui.settings

import com.alianga.idea.deploy.DeployXBundle
import com.alianga.idea.deploy.model.CommandFailurePolicy
import com.alianga.idea.deploy.model.MappingConfig
import com.alianga.idea.deploy.model.ServerConfig
import com.alianga.idea.deploy.model.ScriptRunContext
import com.alianga.idea.deploy.service.ServerManager
import com.alianga.idea.deploy.ui.CommandFieldWithScriptButton
import com.alianga.idea.deploy.ui.ServerDisplay
import com.alianga.idea.deploy.ui.ServerComboRenderer
import com.alianga.idea.deploy.ui.dialog.RemotePathChooserDialog
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.TextBrowseFolderListener
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.ui.ComboBoxWithWidePopup
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.Scrollable

/**
 * 映射编辑对话框
 */
class MappingEditDialog(
    private val existingMapping: MappingConfig?,
    private val isCopyMode: Boolean = false,
    private val prefillData: MappingConfig? = null,
    private val project: Project? = null
) : DialogWrapper(project) {

    /** 服务器列表缓存（combo 索引 -> ServerConfig），避免按文本反解析 id */
    private var comboServers: List<ServerConfig> = emptyList()

    /** 抑制 fillData 设置 selectedIndex 时不触发额外联动 */
    private var suppressServerAction = false

    private val nameField = JBTextField()
    private val localDirField = TextFieldWithBrowseButton()
    private val serverCombo = ComboBoxWithWidePopup<String>()
    private val remoteDirField = TextFieldWithBrowseButton()
    private val backupEnabledCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.enableBackup"))
    private val backupDirField = JBTextField()
    private val backupSourceField = JBTextField()
    private val unzipEnabledCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.enableUnzip"))
    private val unzipDestField = JBTextField()
    private val excludeField = JBTextField()
    private val preCommandEnabledCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.enablePreCommand"))
    private val postCommandEnabledCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.enablePostCommand"))

    /** 1.1.3：命令失败语义 —— 勾选表示 WARN（仅警告继续），不勾选为 FAIL（默认：前置中止/后置计入失败） */
    private val preWarnOnlyCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.preWarnOnly"))
    private val postWarnOnlyCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.postWarnOnly"))
    private val autoCdCheck = JBCheckBox(DeployXBundle.message("dialog.mapping.checkbox.autoCd"), false)

    // 子选项块标签引用（渐进披露：未勾选对应功能时随输入框一起隐藏）
    private val backupDirLabel = JBLabel(DeployXBundle.message("dialog.mapping.label.backupDirectory"))
    private val backupSourceLabel = JBLabel(DeployXBundle.message("dialog.mapping.label.backupSource"))
    private val unzipDestLabel = JBLabel(DeployXBundle.message("dialog.mapping.label.unzipDestination"))
    private val preCommandLabel = JBLabel(DeployXBundle.message("dialog.mapping.label.preUploadCommand"))
    private val postCommandLabel = JBLabel(DeployXBundle.message("dialog.mapping.label.postUploadCommand"))

    /** 带脚本库选择按钮的上传前命令输入组件（多行编辑，含行号，支持全屏） */
    private val preCommandField = CommandFieldWithScriptButton(
        project = project,
        contextProvider = { buildContext() },
        multiline = true,
        preferredScrollSize = JBUI.size(520, 120),
        fullscreenTitle = DeployXBundle.message("dialog.mapping.fullscreen.preCommandTitle")
    )

    /** 带脚本库选择按钮的上传后命令输入组件（多行编辑，含行号，支持全屏） */
    private val postCommandField = CommandFieldWithScriptButton(
        project = project,
        contextProvider = { buildContext() },
        multiline = true,
        preferredScrollSize = JBUI.size(520, 120),
        fullscreenTitle = DeployXBundle.message("dialog.mapping.fullscreen.postCommandTitle")
    )

    // 保存原始ID，编辑时保留，复制/新建时生成新ID
    private val mappingId: String

    init {
        title = when {
            isCopyMode -> DeployXBundle.message("dialog.mapping.copy.title")
            existingMapping != null -> DeployXBundle.message("dialog.mapping.edit.title")
            prefillData != null -> DeployXBundle.message("dialog.mapping.saveAs.title")
            else -> DeployXBundle.message("dialog.mapping.add.title")
        }

        mappingId = when {
            isCopyMode -> MappingConfig.generateId() // 复制时生成新ID
            existingMapping != null -> existingMapping.effectiveId // 编辑时保留原ID
            else -> MappingConfig.generateId() // 新建时生成新ID
        }

        // 先填充服务器下拉框，确保 DialogWrapper.init() / createCenterPanel() 布局时
        // ComboBoxWithWidePopup 已经带有最长项和真实首选宽度，避免先按空列表算成很窄、
        // 之后再 setPreferredSize 也改变不了父布局。
        setupServerCombo()

        init()

        setupLocalDirBrowser()
        setupRemoteDirBrowser()

        // 备份/解压启用状态联动
        backupEnabledCheck.addChangeListener {
            backupDirField.isEnabled = backupEnabledCheck.isSelected
            backupSourceField.isEnabled = backupEnabledCheck.isSelected
        }
        unzipEnabledCheck.addChangeListener {
            unzipDestField.isEnabled = unzipEnabledCheck.isSelected
        }
        preCommandEnabledCheck.addChangeListener {
            preCommandField.isEnabled = preCommandEnabledCheck.isSelected
        }
        postCommandEnabledCheck.addChangeListener {
            postCommandField.isEnabled = postCommandEnabledCheck.isSelected
        }
        // 勾选状态也驱动渐进披露（隐藏整块），保证运行中切换即时生效
        backupEnabledCheck.addChangeListener { updateOptionVisibility() }
        unzipEnabledCheck.addChangeListener { updateOptionVisibility() }
        preCommandEnabledCheck.addChangeListener { updateOptionVisibility() }
        postCommandEnabledCheck.addChangeListener { updateOptionVisibility() }
        backupDirField.isEnabled = false
        backupSourceField.isEnabled = false
        unzipDestField.isEnabled = false
        preCommandField.isEnabled = false
        postCommandField.isEnabled = false

        when {
            prefillData != null -> fillData(prefillData, nameEditable = true)
            existingMapping != null -> fillData(existingMapping, nameEditable = isCopyMode)
        }
    }

    /**
     * 构建脚本运行的上下文，供 CommandFieldWithScriptButton 打开脚本选择对话框时使用。
     */
    private fun buildContext(): ScriptRunContext {
        val serverId = selectedServerId()
        val server = serverId?.let { ServerManager.getInstance().getServer(it) }
        val remoteDir = remoteDirField.text.trim()
        return ScriptRunContext(
            server = server,
            mapping = existingMapping,
            remoteDir = remoteDir.ifBlank { existingMapping?.remoteDir }
        )
    }

    private fun setupServerCombo() {
        comboServers = ServerManager.getInstance().getServers()
        comboServers.forEach { serverCombo.addItem(ServerDisplay.title(it.id, it.name)) }
        if (comboServers.isNotEmpty()) {
            val longest = comboServers.maxBy { ServerDisplay.title(it.id, it.name).length }
            val maxLengthText = ServerDisplay.title(longest.id, longest.name)
            // ComboBoxWithWidePopup 允许下拉弹层比输入框本身更宽，从而完整显示最长的
            // 「服务器id · 名称」。prototypeDisplayValue 让系统按最长项计算首选宽度；
            // 不手动 setPreferredSize，弹层与关闭态宽度均由布局按内容自适应。
            serverCombo.prototypeDisplayValue = maxLengthText
            serverCombo.setMinLength(maxLengthText.length)
        }
        serverCombo.renderer = ServerComboRenderer { index, _ ->
            val i = if (index >= 0) index else serverCombo.selectedIndex
            comboServers.getOrNull(i)
        }
    }

    private fun setupLocalDirBrowser() {
        localDirField.addBrowseFolderListener(
            TextBrowseFolderListener(
                FileChooserDescriptorFactory.createSingleFolderDescriptor()
                    .withTitle(DeployXBundle.message("dialog.mapping.browser.selectLocal"))
                    .withDescription(DeployXBundle.message("dialog.mapping.browser.selectLocal.desc")),
                null
            )
        )
    }

    private fun setupRemoteDirBrowser() {
        remoteDirField.addActionListener {
            // 获取当前选中的服务器
            val server = selectedServerId()?.let { ServerManager.getInstance().getServer(it) }
                ?: return@addActionListener

            if (server.isLocal) {
                // LOCAL 服务器：remoteDir 实际是本地目标目录，改用本地目录选择器
                val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                    .withTitle(DeployXBundle.message("dialog.mapping.browser.selectLocal"))
                    .withDescription(DeployXBundle.message("dialog.mapping.browser.selectLocal.desc"))
                val fileChooser = com.intellij.openapi.fileChooser.FileChooserFactory.getInstance()
                    .createFileChooser(descriptor, project, remoteDirField)
                val chosen = fileChooser.choose(null, null)
                if (chosen.isNotEmpty()) {
                    remoteDirField.text = chosen.first().path
                }
            } else {
                // SSH 服务器：打开远程路径选择对话框
                val currentPath = remoteDirField.text.trim().ifBlank { "/" }
                val dialog = RemotePathChooserDialog(server, currentPath)
                if (dialog.showAndGet()) {
                    remoteDirField.text = dialog.getSelectedPath()
                }
            }
        }
        // 设置工具提示
        remoteDirField.toolTipText = DeployXBundle.message("dialog.mapping.tooltip.remotePathBrowse")
    }

    private fun fillData(mapping: MappingConfig, nameEditable: Boolean) {
        nameField.text = mapping.name
        nameField.isEnabled = nameEditable
        localDirField.text = mapping.localDir
        remoteDirField.text = mapping.remoteDir

        // 备份配置
        backupEnabledCheck.isSelected = mapping.backupEnabled
        backupDirField.text = mapping.backupDir
        backupDirField.isEnabled = mapping.backupEnabled
        backupSourceField.text = mapping.backupSource
        backupSourceField.isEnabled = mapping.backupEnabled

        // 解压配置
        unzipEnabledCheck.isSelected = mapping.unzipEnabled
        unzipDestField.text = mapping.unzipDest
        unzipDestField.isEnabled = mapping.unzipEnabled

        excludeField.text = mapping.exclude.joinToString(", ")

        // 上传前/后命令启用状态（兼容旧配置）
        preCommandEnabledCheck.isSelected = mapping.effectivePreCommandEnabled
        postCommandEnabledCheck.isSelected = mapping.effectivePostCommandEnabled
        preCommandField.isEnabled = mapping.effectivePreCommandEnabled
        postCommandField.isEnabled = mapping.effectivePostCommandEnabled
        // 1.1.3：命令失败语义
        preWarnOnlyCheck.isSelected = mapping.preCommandFailurePolicy == CommandFailurePolicy.WARN
        postWarnOnlyCheck.isSelected = mapping.postCommandFailurePolicy == CommandFailurePolicy.WARN

        // 检测自动 cd 模式
        val remoteDir = mapping.remoteDir
        val cdPrefix = "cd $remoteDir && "
        if (mapping.preCommand.startsWith(cdPrefix)) {
            autoCdCheck.isSelected = true
            preCommandField.text = mapping.preCommand.removePrefix(cdPrefix)
        } else {
            autoCdCheck.isSelected = false
            preCommandField.text = mapping.preCommand
        }
        if (mapping.postCommand.startsWith(cdPrefix)) {
            autoCdCheck.isSelected = true
            postCommandField.text = mapping.postCommand.removePrefix(cdPrefix)
        } else {
            postCommandField.text = mapping.postCommand
        }

        val servers = ServerManager.getInstance().getServers()
        val index = servers.indexOfFirst { it.id == mapping.serverId }
        if (index >= 0) {
            suppressServerAction = true
            try { serverCombo.selectedIndex = index } finally { suppressServerAction = false }
        }
        updateOptionVisibility()
    }

    /** 渐进披露：未勾选的子选项块（含标签与输入框）整体隐藏，表单高度自动收缩 */
    private fun updateOptionVisibility() {
        val backup = backupEnabledCheck.isSelected
        backupDirLabel.isVisible = backup
        backupDirField.isVisible = backup
        backupSourceLabel.isVisible = backup
        backupSourceField.isVisible = backup
        val unzip = unzipEnabledCheck.isSelected
        unzipDestLabel.isVisible = unzip
        unzipDestField.isVisible = unzip
        val pre = preCommandEnabledCheck.isSelected
        preCommandLabel.isVisible = pre
        preCommandField.isVisible = pre
        preWarnOnlyCheck.isVisible = pre
        preWarnOnlyCheck.isEnabled = pre
        val post = postCommandEnabledCheck.isSelected
        postCommandLabel.isVisible = post
        postCommandField.isVisible = post
        postWarnOnlyCheck.isVisible = post
        postWarnOnlyCheck.isEnabled = post
        autoCdCheck.isVisible = pre || post
    }

    override fun createCenterPanel(): JComponent {
        val panel = FormBuilder.createFormBuilder()
            .addLabeledComponent(DeployXBundle.message("dialog.mapping.label.name"), nameField)
            .addLabeledComponent(DeployXBundle.message("dialog.mapping.label.localDir"), localDirField)
            .addLabeledComponent(DeployXBundle.message("dialog.mapping.label.targetServer"), serverCombo)
            .addLabeledComponent(DeployXBundle.message("dialog.mapping.label.remoteDir"), remoteDirField)
            .addVerticalGap(JBUI.scale(8))
            .addComponent(backupEnabledCheck)
            .addLabeledComponent(backupDirLabel, backupDirField)
            .addLabeledComponent(backupSourceLabel, backupSourceField)
            .addVerticalGap(JBUI.scale(8))
            .addComponent(unzipEnabledCheck)
            .addLabeledComponent(unzipDestLabel, unzipDestField)
            .addLabeledComponent(DeployXBundle.message("dialog.mapping.label.excludeRules"), excludeField)
            .addVerticalGap(JBUI.scale(12))
            .addComponent(preCommandEnabledCheck)
            .addLabeledComponent(preCommandLabel, preCommandField)
            .addComponent(preWarnOnlyCheck)
            .addVerticalGap(JBUI.scale(4))
            .addComponent(postCommandEnabledCheck)
            .addLabeledComponent(postCommandLabel, postCommandField)
            .addComponent(postWarnOnlyCheck)
            .addComponent(autoCdCheck)
            .panel

        // 表单较高：小屏下纵向滚动，避免按钮/字段被裁切；禁止横向滚动以免把浏览按钮藏到视口外。
        // 内容跟踪视口宽度，避免外层滚动条与命令编辑器内层滚动抢宽度；滚轮单位用 JBUI。
        val scrollable = object : JPanel(BorderLayout()), Scrollable {
            init { add(panel, BorderLayout.NORTH) }
            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
            override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(16)
            override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = JBUI.scale(64)
            override fun getScrollableTracksViewportWidth(): Boolean = true
            override fun getScrollableTracksViewportHeight(): Boolean = false
        }
        return JBScrollPane(scrollable).apply {
            border = JBUI.Borders.empty()
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            preferredSize = JBUI.size(640, 560)
        }
    }

    override fun doValidate(): ValidationInfo? {
        if (nameField.text.isBlank()) return ValidationInfo(DeployXBundle.message("dialog.validation.nameRequired"), nameField)
        if (localDirField.text.isBlank()) return ValidationInfo(DeployXBundle.message("dialog.validation.localDirRequired"), localDirField)
        if (serverCombo.selectedItem == null) return ValidationInfo(DeployXBundle.message("dialog.validation.selectTargetServer"), serverCombo)
        if (remoteDirField.text.isBlank()) return ValidationInfo(DeployXBundle.message("dialog.validation.remoteDirRequired"), remoteDirField)
        if (backupEnabledCheck.isSelected && backupDirField.text.isBlank()) {
            return ValidationInfo(DeployXBundle.message("dialog.validation.backupDirRequired"), backupDirField)
        }
        if (unzipEnabledCheck.isSelected && unzipDestField.text.isBlank()) {
            return ValidationInfo(DeployXBundle.message("dialog.validation.unzipDestRequired"), unzipDestField)
        }
        return null
    }

    /** 当前选中服务器 id：按 combo 索引反查，避免按文本「id - 名称」反解析出歧义 */
    private fun selectedServerId(): String? {
        val idx = serverCombo.selectedIndex
        return comboServers.getOrNull(idx)?.id
    }

    fun getMappingConfig(): MappingConfig {
        val serverId = selectedServerId().orEmpty()
        val remoteDir = remoteDirField.text.trim()

        val rawPreCommand = preCommandField.trimmedText()
        val rawPostCommand = postCommandField.trimmedText()
        val preCommand = if (autoCdCheck.isSelected && rawPreCommand.isNotBlank()) {
            "cd $remoteDir && $rawPreCommand"
        } else {
            rawPreCommand
        }
        val postCommand = if (autoCdCheck.isSelected && rawPostCommand.isNotBlank()) {
            "cd $remoteDir && $rawPostCommand"
        } else {
            rawPostCommand
        }

        return MappingConfig(
            id = mappingId,
            name = nameField.text.trim(),
            localDir = localDirField.text.trim(),
            serverId = serverId,
            remoteDir = remoteDir,
            backupEnabled = backupEnabledCheck.isSelected,
            backupDir = backupDirField.text.trim(),
            backupSource = backupSourceField.text.trim(),
            unzipEnabled = unzipEnabledCheck.isSelected,
            unzipDest = unzipDestField.text.trim(),
            exclude = excludeField.text.split(",").map { it.trim() }.filter { it.isNotEmpty() },
            preCommandEnabled = preCommandEnabledCheck.isSelected,
            preCommand = preCommand,
            postCommandEnabled = postCommandEnabledCheck.isSelected,
            postCommand = postCommand,
            preCommandFailurePolicy = if (preWarnOnlyCheck.isSelected) CommandFailurePolicy.WARN else CommandFailurePolicy.FAIL,
            postCommandFailurePolicy = if (postWarnOnlyCheck.isSelected) CommandFailurePolicy.WARN else CommandFailurePolicy.FAIL
        )
    }
}
