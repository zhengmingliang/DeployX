package com.alianga.idea.deploy.ui

import com.intellij.util.ui.JBUI
import javax.swing.Box

/**
 * DeployX 间距令牌（对应《设计规范 · 令牌与组件》间距表）。
 *
 * 统一表单缩进与组件间距的取值，所有值经 [JBUI.scale] 按 DPI 缩放，
 * 调用方不得再直接书写裸像素（createHorizontalStrut(4) / emptyLeft(22) 等）。
 *
 * 语义约定：
 * - [subIndent]：复选框展开的子字段 / 映射单选组的二级缩进（一个缩进层级）
 * - [cmdIndent]：命令块等更深层级的缩进（1.5 个缩进层级）
 * - [strut]：按钮组等行内小间距
 * - [groupGap]：分组之间的垂直间距
 *
 * @author 郑明亮
 */
object DeployXSpacing {

    /** 二级缩进（子字段 / 单选组）：16px 基准 */
    fun subIndent(): Int = JBUI.scale(16)

    /** 命令块等更深层缩进：24px 基准 */
    fun cmdIndent(): Int = JBUI.scale(24)

    /** 行内小间距（按钮之间）：4px 基准 */
    fun strut(): Int = JBUI.scale(4)

    /** 行内中等间距（历史工具栏等）：8px 基准 */
    fun strutMedium(): Int = JBUI.scale(8)

    /** 水平 strut：按钮组之间的行内小间距 */
    fun horizontalStrut(): java.awt.Component = Box.createHorizontalStrut(strut())

    /** 水平 strut（中等）：工具栏控件间距 */
    fun horizontalStrutMedium(): java.awt.Component = Box.createHorizontalStrut(strutMedium())
}
