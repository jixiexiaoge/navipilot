package com.jixiexiaoge.drivingassist.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 全局设计令牌（2026-11-29）。
 *
 * ## 为什么要有这个文件
 *
 * 之前全项目散着 **448 处硬编码 `Color(0x…)`**：光深色底就混用 `0xFF0A0E1A` / `0xFF0B1220` /
 * `0xFF16233A` / `0xFF111827`，主题高亮蓝又有 `2563EB` / `38BDF8` / `7DD3FC` 三套。结果是
 * 每打开一个新面板，底色与强调色都略有不同 —— 用户说不清哪里怪，但就是「拼装感」。
 *
 * 这里只做一件事：**把「该用哪个色 / 多大圆角 / 多大字」变成有名字的常量**。
 * 不追求一次改完全部 448 处（那会引入大量无收益的 diff 与视觉回归风险），
 * 而是新写的界面一律取令牌，改到的界面顺手换掉。
 *
 * ## 三层背景的意义
 *
 * 深色界面靠"亮度阶梯"表达层级，而不是靠描边：
 * - [Bg]：页面底（最暗，接近黑但不纯黑，长时间看不刺眼）
 * - [Surface1]：一级卡片（驾驶卡、列表项）
 * - [Surface2]：二级卡片（卡片里的区块、输入框）
 * - [Surface3]：悬浮/激活态（浮层、被选中的芯片）
 *
 * 描边只在"必须分隔但亮度差不够"时用 [Border]，且永远是低饱和灰蓝，不用彩色。
 */
object AppColors {
    /** 页面底。比纯黑亮一档，OLED 上也仍有层次 */
    val Bg = Color(0xFF090E1A)

    /** 一级容器（卡片、列表项、面板底） */
    val Surface1 = Color(0xFF111827)

    /** 二级容器（卡片内区块、输入框、未激活芯片） */
    val Surface2 = Color(0xFF1A2436)

    /** 悬浮 / 激活（浮层、选中芯片、按下态） */
    val Surface3 = Color(0xFF243147)

    /** 唯一的描边色。低饱和灰蓝，绝不用彩色描边表达状态 */
    val Border = Color(0xFF2C3A50)

    /** 更淡的描边（大容器外框，几乎只是区分边界） */
    val BorderSoft = Color(0x14FFFFFF)

    /** 正文（最重要的一行） */
    val TextPrimary = Color(0xFFF1F5F9)

    /** 次要信息（副标题、单位、说明） */
    val TextSecondary = Color(0xFFA6B5C8)

    /** 三级信息（时间戳、极其次要的角标） */
    val TextTertiary = Color(0xFF7D93AD)

    /** 唯一主题高亮蓝。所有"可点 / 选中 / 当前"都用它 */
    val Accent = Color(0xFF38BDF8)

    /** 高亮蓝的低透明度填充（选中芯片底） */
    val AccentFill = Color(0x3338BDF8)

    /** 语义绿：正常 / 已开启 / 已连接 */
    val Green = Color(0xFF22C55E)

    /** 语义琥珀：需要注意 / 待确认 */
    val Amber = Color(0xFFF59E0B)

    /** 语义红：危险 / 失效 / 告警 */
    val Red = Color(0xFFEF4444)

    /** 半透明浮层底（需要压在内容上又要透出一点底的时候） */
    val Scrim = Color(0xE60B1220)

    /** 中性芯片底（未选中） */
    val ChipIdle = Color(0x1AFFFFFF)
}

/**
 * 三级圆角 + 胶囊。
 *
 * 之前 4/6/8/9/10/12/14/16/18dp 九种圆角同时存在，同一屏里胶囊和卡片的曲率互相打架。
 * 收敛成三级（外层大容器 / 中组件 / 小芯片），加一个语义明确的胶囊值。
 *
 * 具体数值复用 [Theme.kt] 里已有的 [AppRadius] 数据类（`LocalAppRadius` 也在用），
 * 这里只提供**现成的 Shape**，省得每个调用点写 `RoundedCornerShape(AppRadius().lg)`。
 */
object AppShapes {
    private val r = AppRadius()

    /** 外层大容器（面板卡片、驾驶卡） */
    val Lg = RoundedCornerShape(r.lg)

    /** 中组件（九宫格、区块卡片） */
    val Md = RoundedCornerShape(r.md)

    /** 小芯片 / 角标 / 按钮 */
    val Sm = RoundedCornerShape(r.sm)

    /** 胶囊（高度 ≤ 28dp 的标签、状态点） */
    val Pill = RoundedCornerShape(999.dp)
}

/**
 * 车载字号底线。
 *
 * 扫描时的分布：`8sp`×11、`9sp`×7、`10sp`×43、`11sp`×96。前三种在车内（手机架在中控、
 * 或副屏、或有反光）基本读不出来，而它们承载的往往正是"这段数据新不新鲜""这是哪一路数据"
 * 这类**决定要不要相信它**的信息 —— 看不清就只能凑近看，那是驾驶分心。
 *
 * 约定：
 * - [Micro] 11sp：只给纯辅助角标（单位、路名、图例），不能再小
 * - [Body] 12sp：正文与按钮副标题
 * - [Title] 14sp：区块标题、主操作按钮
 * - [Headline] 15sp：页面标题
 */
object AppType {
    const val Micro = 11
    const val Body = 12
    const val Title = 14
    const val Headline = 15

    /*
     * sp 版本不做成 `const val`：TextUnit 不是编译期常量（Kotlin 只允许基本类型与 String）。
     * 用 get() 属性：调用点写起来一样，且没有额外对象分配（TextUnit 是 value class）。
     */
    val MicroSp: TextUnit get() = Micro.sp
    val BodySp: TextUnit get() = Body.sp
    val TitleSp: TextUnit get() = Title.sp
    val HeadlineSp: TextUnit get() = Headline.sp
}

/**
 * 等宽数字（tnum）。
 *
 * 车速、转角、倒计时、里程这类数字在以 10Hz 刷新时，比例字体每换一个数字整行宽度都会变，
 * 表现为**数字左右抖动**——在车里尤其明显，像没对齐。`tnum` 让每个数字占同样宽度，
 * 只跳数字不跳版面。
 *
 * 用法：`Text("${speed}", style = AppTextStyle.mono)` 或 `AppTextStyle.numeric(24.sp)`。
 */
object AppTextStyle {
    /** 等宽数字，配合其它 fontSize 使用时用 [numeric] 派生 */
    val Mono = TextStyle(fontFeatureSettings = "tnum")

    /** 派生一个"指定字号 + 等宽数字"的样式 */
    fun numeric(size: androidx.compose.ui.unit.TextUnit): TextStyle =
        TextStyle(fontSize = size, fontFeatureSettings = "tnum")
}
