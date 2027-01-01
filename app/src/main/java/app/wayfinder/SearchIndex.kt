package app.wayfinder

/*
 * Build 18 (B2, B3, B4): Search — every setting and feature, by its name or by what you'd call it. Pure Kotlin (moved from
 * Hub.kt, so SearchIndexTest reads it): the entries, their places, the ranking. The page itself is Hub.kt's SearchPage.
 * - B3 (hF2 / hF20 / D7 / D8): an entry names a registry card ([NavCards]) when its page has one: its title is the card's
 *   (plus a short aside after " · "), its place is the card's path, and A opens the page ON the card (More options too).
 *   An action with a setting card ([ACTION_CARDS]) opens the card; an action alone opens Combos on its row.
 * - B4 (D9 / hF24): typed words match the start of a title's words, or — from 2 letters — of a keyword; titles first.
 * - 1.5-beta3 step H2 (phase 2, question 7 and H-7): the words of the "?" sheets too
 *   ([helpHits()]): a word found only in a sheet's text finds its card (or its page), after every title and keyword hit, and
 *   the result's second line says "in its help" ([SearchEntry.inHelp]); a card hidden now is never offered (one rule).
 */

/** What Search remembers between visits (B2, hF5): the query, the result opened, and that Back is bringing you back (the
 *  page then opens on that result, keyboard closed). Plain values: the page reads them once. */
object SearchState {
    @Volatile var query = ""
    @Volatile var lastResult: String? = null
    @Volatile var returning = false
}

/** One result. [card]: the registry card it opens (its title and place come from there); [action]: an action it is about
 *  (its line says how it is done — [Say.howTo]); [needsPad]: about connected controllers only — left out with the Thor
 *  alone (T18-09). Keep a call on one line: its keywords are its last string (SourceRulesTest lets synonyms through). */
class SearchEntry(
    val title: String, val keywords: String, val page: String,
    val action: ThorAction? = null, val card: NavCard? = null, val needsPad: Boolean = false,
    /** Review fix (D-6): a stand-in, offered only while [insteadOf] is not ([CardVisibility.entryShown]): it says where the
     *  setting that makes it appear is ("High contrast" without Plain lands on Style). */
    val insteadOf: SearchEntry? = null,
    /** 1.5-beta3 step H2: found by the words of its "?" sheet, not by its title or keywords (its line says "in its help"). */
    val inHelp: Boolean = false,
    /** H0 review: a help-only sheet's hit, its help id (two sheets can share a title: the Thor's and a controller's Face
     *  buttons). */
    val helpId: String? = null,
    /** 1.5-beta3 final review (HUB-051): the aside lists the card's own choices (Theme · light, dark, black, your colours), so
     *  its words rank as the name's: "dark" finds Theme first. Most asides only say more, and rank after a name. */
    val asideNames: Boolean = false,
    /** b3za: a page entry's control to land on ([ReturnFocus.pending]): Stick lights turned off lands on Features' own
     *  Stick lights switch, not on the page's first control. Null: the page's first control. */
    val landOn: String? = null,
) {
    /** A registry card's entry: the card's title, then [aside] after " · " ("Brightness · both, top, bottom"). */
    constructor(card: NavCard, aside: String?, keywords: String, action: ThorAction? = null, needsPad: Boolean = false,
                insteadOf: SearchEntry? = null, asideNames: Boolean = false) :
        this(card.title + (aside?.let { " · $it" } ?: ""), keywords, card.page, action, card, needsPad, insteadOf,
            asideNames = asideNames)

    /** Its place, from the registry: the card's path ("Screens › More options › Do not disturb while playing"), else its
     *  page's ("Controller › Combos"). */
    val where: String get() = card?.let { Nav.path(it) } ?: Nav.place(page)

    /** Its stable id on the Search page (Back comes back to it): its card's id, else a help-only sheet's "help:" + its help id,
     *  else "search:" + its title (a stand-in's too: its card has its own entry). */
    val id: String get() = card?.takeIf { insteadOf == null }?.id ?: helpId?.let { "help:$it" } ?: "search:$title"
}

/** 1.5-beta3 step H2: [this] found in its help ([SearchEntry.inHelp]). */
fun SearchEntry.inItsHelp(): SearchEntry = SearchEntry(title, keywords, page, action, card, needsPad, insteadOf, inHelp = true, landOn = landOn)

/** 1.5-beta3 step H2: what a "?" sheet's words find ([entry]: its card's result, else its page's), the sheet's [words] (its
 *  paragraphs, tokens left out) and when its card is drawn ([shown]: a help-only card hidden with its page's switch). */
class HelpHit(val entry: SearchEntry, val words: List<String>, val shown: (CardShown) -> Boolean = { true },
              /** 1.5-beta3 (H-GH F4): each paragraph's words in order, for [helpScore]. */
              val paras: List<List<String>> = listOf(words))

/** 1.5-beta3 step H2: a typed word finds a sheet's words from this many letters (a sheet holds many short words). */
const val HELP_MIN_LETTERS = 3

/** The help-only cards drawn only while Sleep actions is on (SleepPage.kt), as Sleep's four conditions (CardVisibility). */
private val SLEEP_ACTION_CARDS = setOf("sleep:wifi", "sleep:bt", "sleep:tailscale", "sleep:jamesdsp", "sleep:syncthing", "sleep:delay")

/** 1.5-beta3 step H2: one hit per sheet ([HelpText.entries], in its order): a NavCard's opens its card (its Search entry
 *  when it has one), an inset row's its card, a help-only card its page; a kind of page ("extpad:*", "remap:*", …) the page
 *  that lists them (a controller's: with one connected). A card a Simplify switch hides has none.
 *  完整汉化: rebuilt when the language changes — the words are the English text's AND the shown text's, so a Chinese
 *  query finds a sheet by the words of its translated paragraphs ([wordHit] matches inside them). */
private var helpHitsLang: String? = null
private var helpHitsCache: List<HelpHit> = emptyList()
internal fun helpHits(): List<HelpHit> {
    val lang = L10n.language
    if (helpHitsCache.isNotEmpty() && helpHitsLang == lang) return helpHitsCache
    fun pageOf(p: String): Pair<String, Boolean>? = when (p) {
        NavPages.CONTROLLER_PAGE -> HubPage.CONTROLLER to true
        NavPages.GAME, "lights:*" -> HubPage.APPS to false
        "controls:*" -> HubPage.CONTROLS to false
        else -> if (p in HubPage.ALL) p to false else null
    }
    val hits = HelpText.entries.values.mapNotNull { h ->
        val paras = h.paras.map { searchWords(HelpText.TOKEN.replace(L10n.t(it), " ")) }
        // b3za (O-Z3, CTL-169): and the sheet's own title ("Open with a combo"): a help-only sheet's title is in no hit's words
        val words = (paras.flatten() + searchWords(HelpText.TOKEN.replace(L10n.t(h.title), " ")) + searchWords(h.title)).distinct()
        val card = NavCards.byId(h.id) ?: h.parent?.let { NavCards.byId(it) }
        val entry = when {
            card != null && card in simplifyHidden -> null
            card != null && !card.page.endsWith(":*") ->
                (SEARCH_INDEX.firstOrNull { it.card == card && it.insteadOf == null } ?: SearchEntry(card, null, "")).inItsHelp()
            else -> pageOf(card?.page ?: h.page.orEmpty())?.let { (p, pad) ->
                SearchEntry(card?.title ?: h.title, "", p, needsPad = pad, inHelp = true, helpId = h.id.takeIf { card == null }) }
        } ?: return@mapNotNull null
        val shown: (CardShown) -> Boolean = when {
            h.id in SLEEP_ACTION_CARDS -> { s -> s.sleepActions }
            card == NavCards.APP_LIGHTS || h.id.startsWith("lights:") -> { s -> s.lights }
            card != null && card.page.endsWith(":*") -> { s -> CardVisibility.shown(card, s) }
            else -> { _ -> true }
        }
        HelpHit(entry, words, shown, paras)
    }
    helpHitsLang = lang
    helpHitsCache = hits
    return hits
}

/** Scripts written without spaces (Chinese above all): a typed word may sit anywhere inside a token of theirs
 *  (a sheet's Chinese words are whole sentences), not only at its start ([ShownTitle.has]'s rule). */
internal val UNSPACED_SCRIPTS = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
    Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR)

/** A typed word finds [token]: from its start, as everywhere — or, for a word of an unspaced script, anywhere inside it. */
internal fun wordHit(token: String, w: String): Boolean =
    token.startsWith(w) || (w.any { Character.UnicodeScript.of(it.code) in UNSPACED_SCRIPTS } && w in token)

/** B2: a result's stable id ([SearchEntry.id]). */
fun entryId(e: SearchEntry): String = e.id

/** Round 2 (B3): where Combos lands — [focus], a row's id; or [addOn], an action to open "Add a combo"'s list on. */
class ComboLanding(val focus: String?, val addOn: ThorAction? = null)

/** Round 2 (B3): where Combos lands for the row it is sent to ([key]: a Search result's "combo:<ACTION>", a link's way back).
 *  An action's own combo row when the page draws one ([drawn]); else the AYN button's tap or hold row when that is what does
 *  it ([aynTap] / [aynHold]: null while those rows aren't drawn — the result's line said "AYN hold"); else, when Add a combo
 *  offers the action ([offered]: its part is on), its list opens on it — one A reaches its buttons, B lands on "+ Add a combo"
 *  (it opened on the page's first control: the AYN tap's row, unrelated). Any other key is kept. Pure: SearchIndexTest.
 *  1.5-beta2 (Q8, GitHub #51): and its double tap's row ([aynDouble], "ayn:double"). */
fun comboLanding(key: String?, drawn: (ThorAction) -> Boolean, offered: (ThorAction) -> Boolean,
                 aynTap: ThorAction?, aynHold: ThorAction?, aynDouble: ThorAction? = null): ComboLanding {
    val a = key?.let { k -> ThorAction.values().firstOrNull { "combo:${it.name}" == k } } ?: return ComboLanding(key)
    return when {
        drawn(a) -> ComboLanding(key)
        a == aynTap -> ComboLanding("ayn:tap")
        a == aynHold -> ComboLanding("ayn:hold")
        a == aynDouble -> ComboLanding("ayn:double")
        offered(a) -> ComboLanding(null, a)
        else -> ComboLanding(key)
    }
}

/** B3 (D7): the actions that have a setting card — their entry opens the card, never Combos. */
val ACTION_CARDS: Map<ThorAction, NavCard> = mapOf(
    ThorAction.TOGGLE_KEEP_AWAKE to NavCards.AWAKE,
    ThorAction.SCREENSHOT to NavCards.SCREENSHOTS,
    ThorAction.TOGGLE_SECOND_SCREEN to NavCards.GESTURE,
)

// B4: the eight suggestions an empty search shows (named: SUGGESTIONS lists them)
private val S_BRIGHTNESS = SearchEntry(NavCards.BRIGHTNESS, "both, top, bottom", "brightness bright dim dimmer brighter light screen top bottom backlight both 亮度 调亮 调暗 背光 屏幕亮度 明暗")
private val S_SHOTS = SearchEntry(NavCards.SCREENSHOTS, "which screen, where recordings go", "screenshot screenshots take capture picture photo print screen top bottom both stacked target record recording video folder movies gallery saved sound audio game sound 截图 截屏 屏幕截图 录屏 录制 视频 保存 相册 图片 声音", ThorAction.SCREENSHOT)
private val S_COMBOS = SearchEntry("Combos · Home, Back and the AYN button", "buttons combo combos system shortcuts bind chord shortcut hotkey ayn tap hold long press" +
    " order reorder rearrange arrange sort move 组合键 快捷键 连招 按键 长按 双击 排序 换位 顺序", HubPage.CONTROLS)      // 1.5-beta3 step M (F4): Change the order
private val S_GAME_CONTROLS = SearchEntry("Game controls: each game's buttons, gyro and macros", "remap mapping gyro motion aim macro turbo toggle rapid fire stays on reset reset all press the new button chord game controls per game emulator buttons touching touch steam deck one hand one-handed either hand both sticks flick stick tap the screen spot still zone jitter shake d-pad dpad directions guide button xbox ps 游戏按键 映射 改键 陀螺仪 体感 宏 连发 死区 灵敏度 摇杆 十字键 手柄 模拟器 单手 漂移 校准", HubPage.APPS)
private val S_AWAKE = SearchEntry(NavCards.AWAKE, "no screen timeout", "keep awake sleep screen on stay bottom timeout never 保持唤醒 常亮 不休眠 屏幕常亮 超时", ThorAction.TOGGLE_KEEP_AWAKE)
private val S_DND = SearchEntry(NavCards.DND, null, "dnd do not disturb notifications quiet silent game playing focus")
/** b3za: Features' Stick lights switch's id (its card's focusId, Hub.kt's FeaturesPage), where the stand-in lands. */
const val FEATURES_LIGHTS = "features:lights"
internal val S_LIGHTS = SearchEntry("Stick lights (RGB): colour, breathing, strobe, spectrum, screen colour", "rgb led joystick stick lights ring colour color breathing strobe spectrum rainbow screen same together sync both opposite 摇杆灯 灯环 RGB 灯效 呼吸 流光 彩虹 炫彩 同步 颜色", HubPage.LIGHTS)
private val S_TOUR = SearchEntry("Take the tour · how to use Wayfinder", "tour tutorial help guide how to start welcome intro 教程 引导 新手 入门 使用方法 帮助", HubPage.TOUR)

/** B4: what an empty search shows, under "Suggestions". */
internal val S_HIGH_CONTRAST = SearchEntry(NavCards.HIGH_CONTRAST, "with Plain", "high contrast low vision readable legible bold outline outlines accessibility strong text 高对比度 无障碍 可读性 加粗 轮廓 清晰")
val SUGGESTIONS: List<SearchEntry> = listOf(S_BRIGHTNESS, S_SHOTS, S_COMBOS, S_GAME_CONTROLS, S_AWAKE, S_DND, S_LIGHTS, S_TOUR)

/** 1.5-beta3 (D-6, HUB-064): the suggestions offered now: Stick lights not while Features › Stick lights is off. */
fun suggestions(shown: CardShown = CardVisibility.live()): List<SearchEntry> = SUGGESTIONS.filter { CardVisibility.entryShown(it, shown) }

val SEARCH_INDEX: List<SearchEntry> = listOf(
    // ── Screens ──
    S_BRIGHTNESS,
    SearchEntry(NavCards.GESTURE, "turn the bottom screen off / on", "gesture three 3 finger tap swipe blank off black wake screen bottom oled battery turn 底部熄屏 手势 三指 轻点 关闭 黑屏 唤醒 省电", ThorAction.TOGGLE_SECOND_SCREEN),
    SearchEntry(NavCards.WAKE2, "the bottom screen", "double tap wake bottom screen off touch brush thumb 双击 唤醒 底部屏幕 轻触"),
    SearchEntry(NavCards.IDLE, "the bottom screen", "auto off idle timer timeout sleep blank unused bottom screen turn never 自动熄屏 闲置 定时 休眠 底部"),
    SearchEntry("App pairs · two apps, one press", "pair pairs two apps both screens layout combo open together 应用双开 双开 两个应用 同开 布局", HubPage.PAIRS),
    SearchEntry(NavCards.RESTORE, null, "put my screens back restore reboot restart boot apps reopen layout"),
    S_SHOTS,
    SearchEntry(NavCards.COLOUR, "saturation", "colour color saturation vivid oversaturated natural washed oled 饱和度 色彩 鲜艳 偏色 自然"),
    S_DND,
    S_AWAKE,
    // 1.5-beta3 (PNL-283): its aside says where it goes ("corner" found the Recent apps hint first)
    SearchEntry(NavCards.FPS, "FPS, in a corner or anywhere", "fps frame rate framerate counter performance overlay hz size small large compact corner anywhere position move place 帧率 帧数 性能 悬浮 位置 角落 大小 显示"),
    // 1.5-beta3 (2026-11-27): the same switch hides the gesture bar (the small white bar)
    SearchEntry(NavCards.NAVBAR, null, "navigation bar nav bar hide hidden flicker gesture buttons white bar pill gesture bar handle"),
    // 1.5-beta3 (M1): one card for where Wayfinder opens and the combos sheet under it
    SearchEntry(NavCards.WHERE_OPENS, "top or bottom, combos below", "hub screen top bottom placement deck opens your combos controls sheet companion other screen popup pop-up 位置 顶部 底部 放置 组合键 快捷面板 副屏 弹窗"),
    // 1.5-beta3 b3zb (GitHub #153, 2026-11-29): which screens turn off on a TV; slice 7d-2: drawn on every device (one screen: what a plugged-in screen is)
    SearchEntry(NavCards.DOCK_SCREENS, "which screens turn off", "plugged screens turn off top bottom both monitor docked hdmi external display add-on addon dual small usb-c displayport 外接屏幕 显示器 关屏 HDMI 扩展坞 副屏 双屏"),
    // ── Controller ──
    SearchEntry(NavCards.WHICH_SCREEN, "follow touch, lock, move it", "lock focus controller gamepad screen stay follow touch sticky move switch send right stick goes with game moved swap 跟随 触摸 锁定 发送 移动 控制器 切换 屏幕"),
    SearchEntry(NavCards.LAYER, null, "input layer where game controls work everywhere nowhere copy controller emergency home back game controls"),
    SearchEntry(NavCards.GC_SCREEN, "Game controls", "game controls other screen second screen bottom top pause paused pauses keep running resume emulator eden 游戏按键 另一块屏幕 副屏 暂停 保持运行 模拟器"),
    SearchEntry("Test it · stick drift · deadzone", "test controller drift deadzone stick joystick calibrate trigger buttons check 测试 漂移 死区 摇杆 校准 扳机 按键检查", HubPage.PADTEST),
    SearchEntry("Connected controllers (Joy-Con, Bluetooth, USB) · their pages", "joycon joy-con bluetooth usb controller gamepad xbox playstation 8bitdo pro controller pair player remap set up buttons 控制器 手柄 蓝牙 连接 配对 玩家 改键", HubPage.CONTROLLER),
    SearchEntry(NavCards.NAMES_PRINTED, null, "button names xbox nintendo printed on the thor a b x y labels hints"),
    SearchEntry(NavCards.HOME_TWICE, "AYN's setting", "home two presses double press accident accidental twice ayn 双击 主页键 误触"),
    // build 18 (C11, T18-10): the name games list for the Thor's controller (on the Thor's page)
    SearchEntry(NavCards.THOR_NAME, "the Thor's controller", "odin controller name wayfinder emulator eden list two controllers player 1 gamenative gamehub winlator 控制器名称 模拟器 识别 两个控制器 玩家1"),
    // T18-09: one entry for the Thor's face buttons (was two: the styles, and the PlayStation symbols)
    SearchEntry("Face buttons: Nintendo, Xbox or PlayStation", "face buttons nintendo xbox playstation layout abxy swap a b x y button names ps cross circle square triangle symbols prompts 正面按键 布局 交换 按键名 按键标识", HubPage.THOR),
    // dev build 15 (WP2, D1): each controller's own face (its page) — Automatic by default. T18-09: with a controller only
    SearchEntry("A controller's face buttons: Automatic, like the Thor, Nintendo, Xbox or PlayStation", "face buttons controller dualsense ps5 playstation xbox nintendo joy-con automatic like the thor cross circle confirm back swap a b button names 正面按键 手柄 自动 跟随 确认 返回 交换", HubPage.CONTROLLER, needsPad = true),
    SearchEntry("Remove a controller's own controls", "delete remove reset own controls controller every game undo 删除 移除 重置 专属按键 撤销", HubPage.CONTROLLER, needsPad = true),
    // 1.5-beta2 (GitHub #137): its Home too, swapped or cleared there
    SearchEntry("A controller's Home, Back and AYN buttons", "home back ayn button touchpad mute capture share select start spare missing set up swap clear 备用按键 主页 返回 触摸板 静音 截图 分享 设置", HubPage.CONTROLLER, needsPad = true),
    // b19 (H7, ps-F9): its own Home's three choices (its page's "What PS does" card)
    SearchEntry("A controller's Home button: Home, Game + combos or Game only", "ps button guide xbox button capture tap hold emulator menu retroarch mode game combos PS键 导航键 Xbox键 截图 模拟器菜单 组合键", HubPage.CONTROLLER, needsPad = true),
    // dev build 18f: two switches on a controller's page (its card needs which controller: the Controller page, as above)
    SearchEntry("Plays as the Thor's controller (a connected controller)", "seat same as the thor odin emulator eden player 1 one player no mapping again remap merge both drive copy hidden 充当Thor控制器 模拟器 玩家1 合并 映射", HubPage.CONTROLLER, needsPad = true),
    SearchEntry("Touchpad moves the pointer (PlayStation controllers)", "touchpad trackpad mouse pointer cursor click tap scroll two fingers dualsense dualshock ps4 ps5 laptop 触摸板 鼠标 指针 点击 滚动 双指 PlayStation 笔记本", HubPage.CONTROLLER, needsPad = true),
    SearchEntry(NavCards.ORDER, "who is player 1", "player order first one two thor connected controller player 1 玩家顺序 排序 第一 玩家1 控制器", needsPad = true),
    // 1.5-beta3 b3zb (T16): how long a controller that goes away keeps its place (drawn with the Thor alone too, as HANDLES)
    SearchEntry(NavCards.KEEP_PLACE, null, "keep kept place player away disconnect disconnected turned out of range reconnect comes back game closes minutes"),
    // b18m: the global switch (Settings for every controller) — with a controller, as the other controller entries
    SearchEntry(NavCards.SEAT_NEW, null, "new controller first time connect plug mapping map again remap bind rebind dolphin eden emulator same as the thor seat player 1", needsPad = true),
    // 1.5-beta3 (CTL-170): Settings for every controller's own cards, and a controller page's rows, by what you'd call them
    SearchEntry(NavCards.HANDLES, null, "handles controllers bluetooth usb joycon joy-con gamepad read take over android own off"),
    SearchEntry(NavCards.TV, null, "tv monitor dock docked hdmi external screen television big screen"),
    SearchEntry(NavCards.COMBINE, null, "combine joycon joy-con pair two joy-cons one controller together merge left right"),
    SearchEntry("Held sideways (a Joy-Con on its own)", "sideways joycon joy-con single one held turned horizontal sl sr 侧握 单只 横握", HubPage.CONTROLLER, needsPad = true),
    SearchEntry("Aim with motion (a controller's gyro)", "motion gyro aim tilt controller dualsense joycon joy-con pro 体感 瞄准 陀螺仪 倾斜", HubPage.CONTROLLER, needsPad = true),
    SearchEntry("Forget a controller that isn't connected", "forget remove unpair away gone delete controller 忽略 移除 断开 删除 控制器", HubPage.CONTROLLER, needsPad = true),
    // ── Combos: the page's own entries, and the actions without a setting card (A opens Combos on their row) ──
    S_COMBOS,
    SearchEntry("Add a combo · two-button combos held or double-pressed", "add combo new shortcut hotkey chord hold double triple two buttons home back 添加组合键 新建 快捷键 组合 长按 双击 三连 两个按键", HubPage.CONTROLS),
    SearchEntry("AYN's own drawer (keep it with the quick panel)", "ayn drawer odin menu fps dial hold double both panel assistant AYN 抽屉 菜单 快捷面板 助手", HubPage.CONTROLS),
    // 1.5-beta2 (Q8, GitHub #51): the AYN button's third slot (Combos, under its tap and hold). b2d pass (polish): its card,
    // so Combos opens on that row (it opened on the tap row, two rows above)
    SearchEntry(NavCards.AYN_DOUBLE, null, "ayn double tap twice two taps second press button slot"),
    // 1.5-beta3 step M (F5, GitHub D#114 / #76): AYN + a stick with Game controls on
    SearchEntry(NavCards.AYN_GATE, null, "ayn stick sticks flick combo combos trigger dpad hold back game any button"),
    SearchEntry("Swipe with the controller (Shorts, web pages)", "swipe scroll shorts tiktok reels touch finger gesture up down left right next video 滑动 切换 视频 短视频 网页 手势 上一个 下一个", HubPage.CONTROLS),
    // round 2: the topics that are one action land on it as the actions below do ([comboLanding])
    SearchEntry("Record the screen with a combo", "record video screen recording capture clip combo hotkey 录屏 录制 视频 组合键 快捷键", HubPage.CONTROLS, ThorAction.RECORD_SCREEN),
    // 1.5-beta3 (CMB-078): the actions with a setting card, asked for as a combo ("screenshot combo"): their Combos row. The
    // action's own name still finds its card ([ACTION_CARDS]) first
    SearchEntry("Take a screenshot with a combo", "screenshot screenshots capture picture print screen combo combos hotkey shortcut 截图 截屏 组合键 快捷键", HubPage.CONTROLS, ThorAction.SCREENSHOT),
    SearchEntry("Stay awake with a combo", "keep awake stay screen on timeout combo combos hotkey shortcut 保持唤醒 常亮 组合键 快捷键", HubPage.CONTROLS, ThorAction.TOGGLE_KEEP_AWAKE),
    SearchEntry("Bottom screen off / on with a combo", "bottom screen off on blank black wake combo combos hotkey shortcut 底部熄屏 组合键 黑屏 唤醒", HubPage.CONTROLS, ThorAction.TOGGLE_SECOND_SCREEN),
    SearchEntry("Close the other screen's app", "close other screen app bottom top kill quit combo 关闭 另一屏幕 应用 底部 结束 组合键", HubPage.CONTROLS, ThorAction.CLOSE_OTHER),
    // b3zc W06 (O-V1-3): the action's own name found 6 results, none of them it
    SearchEntry("Close this app with a combo", "close this app quit exit kill force stop current game 关闭当前应用 退出 结束 强制停止 游戏", HubPage.CONTROLS, ThorAction.CLOSE_APP),
    SearchEntry("Move / swap apps between the screens", "move switch apps screens top bottom send swap 移动 交换 应用 屏幕 发送", HubPage.CONTROLS, ThorAction.SWAP_OR_SEND),
    SearchEntry("Turn the top screen off / on", "blank off black wake screen top oled battery turn off 顶部熄屏 关屏 黑屏 唤醒 省电", HubPage.CONTROLS, ThorAction.TOGGLE_TOP_SCREEN),
    SearchEntry("Nothing (a combo that does nothing, e.g. Home's tap)", "nothing block disable ignore home tap button does nothing 无操作 禁用 忽略 无功能", HubPage.CONTROLS, ThorAction.NOTHING),
    SearchEntry("Gyro on / off (an action for a combo or a long press)", "gyro motion aim tilt toggle pause long press hold 陀螺仪 体感 开关 暂停 长按", HubPage.CONTROLS, ThorAction.GYRO_TOGGLE),
    SearchEntry("Guide & notes (the game's guide and your notes)", "guide notes walkthrough map single screen overlay companion 攻略 笔记 地图 单屏 浮窗 副屏", HubPage.CONTROLS, ThorAction.GUIDE),
    // 1.5-beta4 (item 8): Wayfinder's Mouse mode (any controller, a TV too) and AYN's own, each by its name
    SearchEntry("Mouse mode (a pointer any controller moves)", "mouse cursor pointer click stick tv controller touch web apps trigger l3 r3 hold 鼠标 指针 光标 点击 摇杆 电视 触摸", HubPage.CONTROLS, ThorAction.MOUSE),
    // 1.5.1 (kb, GitHub #160)
    SearchEntry("Show the keyboard with a combo", "keyboard show open bring back keys text box type combo ime 键盘 呼出 打开 输入 文本框 输入法", HubPage.CONTROLS, ThorAction.SHOW_KEYBOARD),
    SearchEntry("AYN's mouse mode (AYN's virtual mouse)", "mouse cursor pointer virtual stick ayn gamenative AYN 虚拟鼠标 指针 光标 摇杆", HubPage.CONTROLS, ThorAction.AYN_MOUSE),
    // 1.5-beta2 (Q1, GitHub D#127, #3): the Mode press for the game, by every name it has
    // 1.5-beta3 (GitHub D#146, D#135)
    SearchEntry("Both screens dark, the game keeps running", "both screens dark black off oled burn in overnight grind afk idle game running 双屏全黑 熄屏 挂机 整夜 防烧屏 游戏运行", HubPage.CONTROLS, ThorAction.BOTH_DARK),
    SearchEntry("Play / pause music on a combo", "play pause music media spotify youtube song track player background 播放 暂停 音乐 媒体 歌曲 后台", HubPage.CONTROLS, ThorAction.MEDIA_PLAY_PAUSE),
    SearchEntry("Next or previous track on a combo", "next previous track skip song music media 上一曲 下一曲 切歌 音乐 媒体", HubPage.CONTROLS, ThorAction.MEDIA_NEXT),
    SearchEntry("Guide button (Xbox / PS) for the game", "guide mode xbox ps playstation home button moonlight steam link stream streaming 导航键 Xbox PS 主页键 串流", HubPage.CONTROLS, ThorAction.GUIDE_BUTTON),
    SearchEntry("Sleep (both screens off)", "sleep power off screens standby suspend lock button 睡眠 熄屏 待机 锁屏 按键", HubPage.CONTROLS, ThorAction.SLEEP),
    SearchEntry("Close background apps", "clear close kill recent memory ram background 清理后台 内存 杀后台 最近任务", HubPage.CONTROLS, ThorAction.CLEAR_BACKGROUND),
    SearchEntry("Recent apps", "recents multitask overview switcher 最近任务 多任务 后台 切换器", HubPage.CONTROLS, ThorAction.RECENTS),
    // ── Games ──
    S_GAME_CONTROLS,
    SearchEntry("Games (each app's settings)", "per app profile game application app profiles emulator 游戏 应用 每个游戏 设置 模拟器", HubPage.APPS),
    SearchEntry("Game controls off for one game (PokeMMO, native games)", "input layer off one app game pokemmo castlevania native copy controller not working per app 游戏按键关闭 单个游戏 原生 不生效", HubPage.APPS),
    SearchEntry("The controller goes with one game when it moves (per game)", "follow move swap controller focus per game app stays goes with 跟随 移动 交换 控制器 焦点 单个游戏", HubPage.APPS),
    SearchEntry("Share or import game controls", "share import export send file controls profile mapping 分享 导入 导出 文件 按键配置", HubPage.APPS),
    SearchEntry("Wayfinder combos for one app (usual / custom / off)", "per app buttons combos controls custom off game 每个应用 组合键 按键 自定义 关闭", HubPage.APPS),
    SearchEntry("Bottom screen while an app plays (per app)", "per app second screen blank keep on game bottom 底部屏幕 单个应用 熄屏 常亮", HubPage.APPS),
    SearchEntry("Open an app on a chosen screen (per app)", "route open launch always top bottom screen per app routing start 打开位置 指定屏幕 顶部 底部 启动", HubPage.APPS),
    // ── Battery, Sleep ──
    SearchEntry(NavCards.LIMIT80, null, "battery charge limit 80 percent charging odin tools"),
    SearchEntry(NavCards.DIRECT, null, "bypass direct power charging separation plugged battery odin tools"),
    SearchEntry(NavCards.DIRECT_AUTO, null, "bypass direct power automatic auto by itself level percent playing game charging separation rules"),   // 1.5.1 (disc): D163
    SearchEntry("Battery: what the Thor draws now, time left", "battery watts power draw time left hours drain usage 电池 功耗 剩余 续航 功率 掉电", HubPage.BATTERY),
    SearchEntry("Sleep & standby: Wi-Fi / Bluetooth off, lid, battery drain", "sleep standby battery drain wifi bluetooth lid case closed hall deep sleep vpn sync dock 睡眠 待机 WiFi 蓝牙 合盖 休眠 掉电 底座", HubPage.SLEEP),
    SearchEntry(NavCards.LID_PAUSE, "music and videos", "lid close pause music video audio case 合盖 暂停 音乐 视频"),
    SearchEntry(NavCards.WIFI_GUARD, null, "wifi wi-fi scanner scan stuck hot heat warm temperature fan noise core cpu busy bug android restart reboot router wifi7 battery drain"),   // 1.5-beta4
    SearchEntry(NavCards.LID_MAGNET, null, "magnetic magnet magsafe charger charging cable adapter connector usb plug lid sensor hall closed sleeps itself wakes loop pauses music case"),   // 1.5-beta3 (GitHub D#149)
    // ── Quick panel ──
    SearchEntry("Quick panel shortcuts (choose and arrange)", "quick panel drawer shortcuts tiles customize customise choose order arrange grid ayn wifi bluetooth airplane dnd rotate location battery saver dark night dim invert record hotspot cast controller style xbox trigger landscape vibration charge limit direct power 快捷面板 快捷方式 磁贴 排列 排序 WiFi 蓝牙 飞行模式 勿扰 旋转 位置 电池 节省 深色 变暗 反色 录制 热点 投屏 手柄风格 横屏 震动 充电上限 直连供电", HubPage.PANEL),
    SearchEntry(NavCards.PANEL_AYN, null, "ayn button drawer quick panel menu settings performance fan refresh 120hz stats"),
    SearchEntry(NavCards.PANEL_TAKES, null, "quick panel controller touch only keep playing game focus takes"),
    SearchEntry(NavCards.PANEL_TV_HOME, null, "home guide xbox ps button tv monitor docked dock opens quick panel tap controller gamepad pad"),   // 1.5.1 (disc): D165
    // 1.5-beta3 (step P): the panel's cards, by drag and drop; the Frame rate card, Details you choose, the 10-minute history
    SearchEntry(NavCards.PANEL_CARDS, "frame rate, details, media", "quick panel cards card arrange drag drop order hide show frame rate fps average lowest graph details temperature temperatures cpu gpu fan usage storage time left media history minutes widget widgets size large small 快捷面板 卡片 排列 拖动 排序 帧率 平均 温度 风扇 存储 媒体 时长 小组件 大小"),
    // 1.5-beta3 (panel rework): the panel's pages, arranged on the panel itself (PANEL_CARDS is hidden then: simplifyHidden)
    SearchEntry(NavCards.PANEL_ARRANGE, "pages, widgets, Show me how", "quick panel arrange page pages widget widgets shortcut shortcuts tile tiles card cards drag drop move add remove size details battery temperature temperatures controllers app pairs performance fan refresh sound session storage brightness volume frame rate fps media clock top row every page tutorial guide show me how learn reset new page name rename move delete order 快捷面板 排列 页面 小组件 磁贴 卡片 拖动 添加 移除 大小 教程 重命名 删除 顺序"),
    SearchEntry("Quick panel tile that opens an app, a pair or a page", "app tile shortcut launch open app pair page quick panel favourite favorite 磁贴 快捷方式 启动 应用 双开 页面", HubPage.PANEL),
    // 1.5-beta4 (GitHub #156): the ClusterTune tile, added from Arrange on the panel
    SearchEntry("ClusterTune tile (switch its profiles)", "clustertune cluster tune profile profiles underclock cpu speed tuner quick panel tile 调档 降频 CPU 性能 磁贴", HubPage.PANEL),
    // ── Keyboard ──
    SearchEntry("Wayfinder Keyboard (turn on, languages)", "keyboard ime type typing languages layout azerty qwertz french accents input japanese romaji kana kanji chinese pinyin hanzi korean hangul hangeul dubeolsik 键盘 输入法 打字 语言 布局 中文 拼音 日语 韩语 罗马音", HubPage.KEYBOARD),
    SearchEntry(NavCards.KB_WHERE, "the keyboard on the bottom screen", "keyboard placement bottom screen other screen dual type 键盘位置 底部屏幕 副屏 打字"),
    SearchEntry(NavCards.KB_DPAD, "Wayfinder Keyboard", "dpad d-pad keys keyboard typing cursor stick 十字键 方向键 按键 光标 摇杆 打字"),
    SearchEntry(NavCards.KB_COMPACT, "Wayfinder Keyboard", "half screen keys small keyboard compact tv docked one screen main screen overlay over the app top half 半屏键盘 小键盘 紧凑 电视 底座 主屏 悬浮"),   // 1.5.1 (#169)
    SearchEntry(NavCards.KB_BAR, "Wayfinder Keyboard", "black bar keyboard bar navigation bar nav bar strip thin bar hide typing screen top screen eden yuzu name box submits empty hints hint bar shorter smaller shrink empty 黑条 键盘条 导航栏 细条 隐藏 打字 输入框 变窄"),   // 1.5.1 (kb): what it says
    SearchEntry(NavCards.KB_NUMBERS, "Wayfinder Keyboard", "number row numbers digits 123 keyboard typing top row 数字行 数字 顶行 键盘"),   // 1.5-beta2 (Q7)
    // 1.5-beta4 (batch 7, swipe typing, GitHub D#123)
    SearchEntry(NavCards.KB_SWIPE, "Wayfinder Keyboard", "swipe glide gesture slide typing word words trace keyboard 滑行输入 滑动 打字 轨迹 手势"),
    SearchEntry(NavCards.KB_SWIPE_BLOCK, "swipe typing", "offensive swear words curse profanity rude filter block censor swipe 脏话 屏蔽 敏感词 过滤 滑行输入"),
    // 1.5-beta3 (step L): the keys' look, colours and see-through (both keyboards)
    SearchEntry(NavCards.KB_LOOK, "glass, plain, black keys", "keyboard keys look style black oled amoled plain flat gloss glass keycaps theme dark 键盘外观 按键样式 纯色 玻璃 磨砂 主题 深色"),
    SearchEntry(NavCards.KB_COLOURS, "the keyboards' own colours", "keyboard keys colour color colours colors theme letters accent own custom violet ember forest ocean 键盘颜色 自定义 主题 字母 强调色"),
    SearchEntry(NavCards.KB_CLEAR, "see the game through the keys", "see through transparent transparency clear keys keyboard opacity opaque game behind 透明 透视 键盘 不透明 背后"),
    SearchEntry(NavCards.KB_SPEED, "the trackpad", "mouse sensitivity speed cursor trackpad touch slower faster left right side hand buttons plus minus 触摸板 鼠标 灵敏度 光标 快慢 左右手 按键"),   // 1.5.1 (panel): GitHub #166
    SearchEntry(NavCards.KB_EDGE, null, "scroll strip edge side wheel one finger trackpad mouse laptop"),   // 1.5.1 (disc): D164
    // 1.5-beta3 (F10): Keyboard & mouse is a fold named after it — its entries open it (their cards are in it)
    SearchEntry(NavCards.KB_DECK, null, "deck trackpad mouse cursor pc keys f1 esc numpad emulator retroarch hotkeys media video volume game keys send keys use the controller here gamepad"),
    SearchEntry(NavCards.KB_MYPAD, "your own buttons (snippets, key combos)", "my pad custom buttons snippet text shortcut combo macro ctrl 自定义按键 文本 快捷短语 组合键 宏"),
    SearchEntry(NavCards.KB_PADS, "RetroArch keys, video, trackpad", "each app pad deck retroarch video streaming trackpad automatic remember last 每个应用 键盘 视频 串流 触摸板 自动记忆"),
    // 1.5-beta3 (F14, GitHub #65)
    SearchEntry(NavCards.KB_SHOWN, "hide pads and trackpad modes", "which pads show hide pad pads tabs choose keyboards numpad emulator media video my pad trackpad modes mouse touch direct fewer 显示隐藏 键盘选择 数字键盘 模拟器 媒体 视频 自定义面板 触摸板 鼠标"),
    SearchEntry("Trackpad Direct mode (touch = the game's screen)", "direct touch trackpad swipe touchscreen game screen mouse deck megingiard pointer dot hide cursor invisible 直接触摸 触控板 滑动 游戏画面 鼠标 指针 隐藏 光标", HubPage.KEYBOARD),
    // ── More: Sound, Stick lights, Appearance, Hints, Features, Help ──
    SearchEntry(NavCards.VOLUME, "both, top, bottom", "volume sound audio both screens bottom speaker balance louder quieter linked 音量 双屏 底部 扬声器 平衡 联动"),
    SearchEntry(NavCards.SPEAKER, "EQ", "speaker audio sound fix eq equalizer dsp loud bass treble tuning widener stereo 扬声器 修复 均衡器 响度 低音 高音 声场 立体声"),
    SearchEntry(NavCards.HEADEQ, "per output", "headphones earbuds airpods bluetooth usb dac jack wired eq equalizer bass treble curve preset per output jamesdsp import file autoeq apo graphiceq parametric 耳机 蓝牙 有线 均衡器 低音 高音 曲线 预设 导入"),
    SearchEntry(NavCards.BOOST, "louder than the maximum", "volume boost booster louder amplify gain loud 音量增强 增强 扩音 更响"),
    SearchEntry(NavCards.LINKED, null, "volume linked both screens top bottom buttons same jamesdsp widener stereo"),
    S_LIGHTS,
    // review fix (D-6): with Features › Stick lights off its page is gone; the words land on Features, where it turns on
    SearchEntry("Stick lights · turned off in Features", S_LIGHTS.keywords, HubPage.FEATURES, insteadOf = S_LIGHTS, landOn = FEATURES_LIGHTS),
    SearchEntry(NavCards.LIGHTS_FOLLOW, "stick lights", "lights brightness follow dim screen auto rgb led night 灯光 亮度 跟随 变暗 自动 RGB 夜间"),
    // 1.5-beta4 (GitHub D#154)
    SearchEntry(NavCards.LIGHTS_LOW, "stick lights", "low battery blink red alert warning charge charger plug level percent lights rings led do not disturb 低电量 闪红 警告 充电 电量 灯环 勿扰"),
    // 1.5-beta3 (step L): "flat" left Theme and Your own colours, so "flat" finds Style first
    SearchEntry(NavCards.THEME, "light, dark, black, your colours", "theme dark light black oled mode colours colors night pure amoled custom own 主题 深色 浅色 纯黑 夜间 自定义", asideNames = true),
    SearchEntry(NavCards.OWN_COLOURS, "your colours, colour codes", "colour color custom hex picker theme background text accent card 自定义颜色 色值 选择器 主题 背景 文字 强调"),
    SearchEntry(NavCards.COLOUR_SET, "blue, violet, ember, forest, ocean", "colour color colours colors palette set theme purple violet orange ember green forest teal ocean cyan blue accent tint 配色 紫色 橙色 森林 海洋 青色 蓝色"),
    SearchEntry(NavCards.STYLE, "glass or plain", "plain flat simple glass gloss glossy solid matte shiny blur style look performance battery power 玻璃 纯色 透明 磨砂 质感 外观"),
    S_HIGH_CONTRAST,
    // review fix (D-6): High contrast is drawn with Plain only; before that, its words land on Style, where Plain is
    SearchEntry(NavCards.STYLE, "high contrast comes with Plain", S_HIGH_CONTRAST.keywords, insteadOf = S_HIGH_CONTRAST),
    // 1.5-beta2 (GitHub #134)
    SearchEntry(NavCards.BUTTON_COLOURS, "coloured, one colour, your own", "button buttons colour color colours colors face abxy xbox playstation nintendo letters marks badge badges recolour recolor custom caps mono monochrome thor rainbow snes red yellow blue green printed shoulder shoulders trigger triggers bumper start select home dpad d-pad stick click other buttons 按键颜色 正面 字母 标识 彩色 单色 彩虹 肩键 扳机"),
    SearchEntry(NavCards.BACKDROP, "what's behind or aurora", "background wallpaper blur glass aurora transparent backdrop behind 背景 壁纸 模糊 玻璃 透出 极光 透明"),
    SearchEntry(NavCards.SEE_THROUGH, "transparency, blur", "transparent transparency blur glass see through opaque background frost 透明度 模糊 玻璃 透视 不透明 磨砂"),
    SearchEntry(NavCards.REFRACTION, null, "glass refraction distortion lens light liquid highlight performance"),
    SearchEntry(NavCards.HUB_SCREEN, "which screen Wayfinder opens on", "hub screen top bottom placement deck opens 打开位置 顶部 底部 放置 副屏"),
    SearchEntry(NavCards.ANIMATE, null, "animation slide glass transition move"),                     // 1.5-beta3 (F8): Appearance
    SearchEntry("Hints & pop-ups · turn them off", "hints tips popups pop-ups tooltips notifications overlay off your controls 提示 气泡 弹窗 通知 浮层 关闭", HubPage.HINTS),
    SearchEntry(NavCards.RECENTS_HINT, "smaller, off, corner", "recents hint compact small corner hide recent apps preview show see 最近任务 提示 紧凑 角落 隐藏 预览"),
    SearchEntry(NavCards.COMBO_LIST, null, "hint tooltip cheat sheet popup pop-up hold home back ayn list off preview show see " +
        "see-through transparent transparency opacity cards look style 透明 透明度 模糊 卡片 外观"),      // 1.5-beta3 step M (F27)
    SearchEntry(NavCards.YOUR_COMBOS, null, "your controls sheet bottom screen popup pop-up combos companion off"),
    // 1.5-beta3 (GitHub D#140)
    SearchEntry(NavCards.COMBO_PILLS, null, "pop up popup toast confirm confirmation brightness volume message combo after screenshot saved done"),
    SearchEntry(NavCards.AUTO_BACKUP, null, "automatic auto backup backups daily weekly folder save copy schedule"),     // 1.5-beta3
    SearchEntry("Features · make Wayfinder simpler (lite)", "features lite simple simpler minimal just swap screens turn off parts disable 精简 功能 开关 只换屏 禁用 部分 简单", HubPage.FEATURES),
    S_TOUR,
    // 1.5-beta3 step K (F28): the language of Wayfinder's words
    SearchEntry(NavCards.LANGUAGE, "English until you pick one", "language languages translation translate translated locale english words app 语言 切换 界面语言 翻译 英文"),
    SearchEntry(NavCards.A11Y, "turn Wayfinder off or on", "accessibility service permission setup enable turn off disable stop pause quit wayfinder game refuses blocked anticheat cheat detection 无障碍服务 权限 开启 关闭 停止 退出 反作弊 检测 拦截"),
    SearchEntry(NavCards.UPDATES, "once a day", "update updates new version github check release 更新 新版本 检查 发布"),
    // b19 (I12): the Guide's site data, by what you'd call it
    SearchEntry(NavCards.GUIDE_DATA, "cookies", "cookie cookies site data clear browser cache storage sign in login privacy banner check forget guide 缓存 登录 隐私 浏览器 清除"),
    // 1.5-beta2 (Q10): the pinned pages' offline copies, next to it
    SearchEntry(NavCards.GUIDE_COPIES, "pinned pages", "offline copy copies saved page pages pinned pin archive storage space free delete guide 固定页面 离线 副本 保存 归档 空间 删除"),
    SearchEntry(NavCards.BACKUP, "and restore your settings", "backup back up restore export import save settings file new thor reinstall 备份 恢复 导出 导入 保存 设置 重装"),
    // round 2 (B20, FTU-18): the setup check's own words on Help (its "Battery optimisation" row is gone: a keyword now)
    SearchEntry("Android won't put it to sleep · keep Wayfinder running", "battery optimisation optimization background killed stopped sleep allow 电池优化 后台 被杀 允许 省电", HubPage.HELP),
    SearchEntry(NavCards.HELP_ACCESS, "moving apps, brightness, sleep", "root shizuku backend pservice status system access selinux 后端 权限 状态"),
    // 1.5-beta3 (F6): Sleep's log, for a bug report
    SearchEntry(NavCards.SLEEP_LOG, "copy report", "sleep log report copy what it did bug standby wake 睡眠 报告 复制 日志 待机"),
    SearchEntry(NavCards.HELP_SCREEN_LOG, "copy report", "screen log black bottom screen off ayn report bug sleep wake display memory ram closed killed low memory 屏幕 日志 报告 复制 黑屏 内存"),   // 1.5 (GitHub #159), 1.5.1 (ram-c): memory
    SearchEntry(NavCards.MEM_GUARD, null, "memory ram killer lmk lmkd low memory closes apps closed killed restart restarts wayfinder bottom screen app game crash perfconfigstore"),   // 1.5.1 (ram-g)
    // 1.5-beta3 bug fixes (GSL-108): Sleep's four conditions, offered only while Sleep actions is on (CardVisibility)
    SearchEntry(NavCards.SLEEP_BATTERY, "sleep actions", "sleep standby battery level low percent below condition only 睡眠条件 电量 低于"),
    SearchEntry(NavCards.SLEEP_CHARGING, "sleep actions", "sleep standby charging charger plugged not condition only 睡眠条件 充电 中"),
    SearchEntry(NavCards.SLEEP_SAVER, "sleep actions", "sleep standby battery saver power saving condition only 睡眠条件 省电"),
    SearchEntry(NavCards.SLEEP_HOURS, "sleep actions", "sleep standby hours time night window schedule condition only 睡眠条件 时间段 夜间"),
).filter { it.card !in simplifyHidden }     // 1.5-beta3: a card a Simplify switch keeps off its page is never a result
// 1.5-beta3 (D-6): and a card another setting keeps off its page now is left out when searching ([CardVisibility], [search])

/** [s]'s words, lower case: letters and digits ("Wi-Fi" → "wi", "fi"; "80 %" → "80", "%"). */
private fun searchWords(s: String): List<String> = s.lowercase().split(Regex("[^\\p{L}\\p{N}%]+")).filter { it.isNotEmpty() }

/** B4 (D9 / hF24): the entries matching [q] — each typed word starts a word of the title, or (from 2 letters) of a keyword
 *  — best first: the title starts with the query (4), every word starts a word of the name (3, the title before " · "), of
 *  the title (2), a keyword (1); then the shorter name, the shorter title. [hasPad]: a controller is connected (T18-09: else the controller-only entries are left out). Round 2 (B3):
 *  [allows] = a combo's action is in use with the parts on now ([Features.allows]) — an action alone whose part is off is left
 *  out, as Add a combo's list leaves it out (nothing on Combos to land on). An empty query matches nothing (the page shows
 *  [SUGGESTIONS]). */
fun search(q: String, hasPad: Boolean = true, allows: (ThorAction) -> Boolean = { true },
           shown: CardShown = CardVisibility.live()): List<SearchEntry> {
    val typed = searchWords(q)
    if (typed.isEmpty()) return emptyList()
    val whole = q.trim().lowercase()
    val found = byTitles(typed, whole, hasPad, allows, shown)
    // 1.5-beta3 step H2: then the "?" sheets whose words hold every typed word, each card once (titles first)
    val seen = found.mapTo(HashSet()) { it.id }
    // H0 review: a help-only sheet's hit has its own id; one a title hit already shows (same title, same page) once only
    val titled = found.mapTo(HashSet()) { it.title to it.page }
    val helpTyped = helpWords(typed)
    val inHelp = helpHits().asSequence()
        .filter { hasPad || !it.entry.needsPad }
        .filter { CardVisibility.entryShown(it.entry, shown) && it.shown(shown) }
        .filter { h -> helpTyped.all { w -> w.length >= HELP_MIN_LETTERS && h.words.any { wordHit(it, w) } } }
        // 1.5-beta3 (H-GH F4): the sheets that hold the words best first, else in their order
        .sortedByDescending { helpScore(helpTyped, it) }
        .map { it.entry }
        .filter { (it.helpId == null || (it.title to it.page) !in titled) && seen.add(it.id) }
        .toList()
    return found + inHelp
}

/** b3za (O-Z3, CTL-169): the typed words a sheet's text is searched for: those of [HELP_MIN_LETTERS] letters or more when
 *  one is ("open with a combo" = open, with, combo; "plays as" = plays); all of them else (then nothing in the sheets). A
 *  short word ("a", "as") rejected every sheet. */
internal fun helpWords(typed: List<String>): List<String> = typed.filter { it.length >= HELP_MIN_LETTERS }.ifEmpty { typed }

/** [search]'s title and keyword hits (B4). */
private fun byTitles(typed: List<String>, whole: String, hasPad: Boolean, allows: (ThorAction) -> Boolean,
                     shown: CardShown): List<SearchEntry> {
    return SEARCH_INDEX.asSequence()
        .filter { hasPad || !it.needsPad }
        // 1.5-beta3 (D-6, one rule): never a card its page doesn't draw now (Stick lights off, Sleep's conditions without
        // Sleep actions, High contrast without Plain, the colour sets under Your colours, the glass rows under Plain / Black)
        .filter { CardVisibility.entryShown(it, shown) }
        .filter { e -> e.card != null || e.action?.let(allows) != false }
        .mapNotNull { e ->
            val title = indexWords(e.title)
            // final review (HUB-051): an aside that lists the card's own choices counts as its name ([SearchEntry.asideNames])
            val name = if (e.asideNames) title else indexWords(e.title.substringBefore(TITLE_ASIDE))
            val keys = indexWords(e.keywords)
            // 1.5-beta4 (D#128 F9, H7 a): the title as the page shows it in the language picked, found too
            val shown = shownTitle(e.title)
            val shownName = if (shown == null) null else if (e.asideNames) shown else shownTitle(e.title.substringBefore(TITLE_ASIDE))
            fun inTitle(w: String) = title.any { it.startsWith(w) } || (shown != null && shown.has(w))
            if (!typed.all { w -> inTitle(w) || (w.length >= 2 && keys.any { wordHit(it, w) }) }) null
            else Ranked(e, when {
                // 1.5-beta3 (KBD-012): "see through" starts "See-through keys" too (the words, not the dash); final review
                // (HUB-062): "popup" starts "Pop-ups that confirm what you did" too (the dashed word joined)
                e.title.lowercase().startsWith(whole) || searchWords(e.title).joinToString(" ").startsWith(typed.joinToString(" "))
                    || joinedWords(e.title).startsWith(typed.joinToString(" ")) || shown?.text?.startsWith(whole) == true -> 4
                // 1.5-beta3 (PNL-283): the name's words before the aside's ("frame rate": Show the frame rate before
                // "Panel cards · frame rate, details, media")
                typed.all { w -> name.any { it.startsWith(w) } || shownName?.has(w) == true } -> 3
                typed.all { inTitle(it) } -> 2
                else -> 1
            }, keyPlace = typed.sumOf { w -> if (inTitle(w)) 0 else keys.indexOfFirst { it.startsWith(w) } })
        }
        // final review: keyword hits by where the word sits in the keywords (they are written main word first: "deck" finds
        // Keyboard & mouse for games, "abxy" Face buttons, "odin" Its name in games), then the shorter NAME (1.5-beta3,
        // CTL-169: the aside after " · " says more, it isn't the name), then the shorter title
        .sortedWith(compareByDescending<Ranked> { it.rank }.thenBy { it.keyPlace }
            .thenBy { it.entry.title.substringBefore(TITLE_ASIDE).length }.thenBy { it.entry.title.length })
        .map { it.entry }.toList()
}

/**
 * 1.5-beta4 (D#128 F9, H7 a): a title as shown in the language picked ([L10n.t], the same lookup the page draws it
 * with), lower case; null in English or when it has no translation (the English words already match). A typed word is found
 * at the start of one of its words, or anywhere in it for a language written without spaces (Chinese, Japanese, Thai: a
 * word there is any run of characters).
 */
internal class ShownTitle(val text: String) {
    private val words = searchWords(text)
    private val unspaced = text.any { c -> Character.UnicodeScript.of(c.code) in UNSPACED_SCRIPTS }
    fun has(w: String): Boolean = words.any { it.startsWith(w) } || (unspaced && w in text)
}

private fun shownTitle(english: String): ShownTitle? {
    if (L10n.english) return null
    val t = L10n.t(english)
    return if (t == english) null else ShownTitle(t.lowercase())
}

/** A title or keyword hit, its rank (4 the title starts with the typed words … 1 keywords only), and for a keyword hit the
 *  typed words' places in its keywords ([byTitles]; 0 for a word found in the title). */
private class Ranked(val entry: SearchEntry, val rank: Int, val keyPlace: Int)

/** A result's title: its name, then " · " and a short aside ([SearchEntry]'s card constructor). */
private const val TITLE_ASIDE = " · "

/** 1.5-beta3 (KBD-012): [s]'s words ([searchWords]) and each word written with a dash or a dot also joined ("D-pad": "d",
 *  "pad" and "dpad"), so "dpad" finds "The D-pad picks the keys" by its name. */
private fun indexWords(s: String): List<String> {
    val parts = searchWords(s)
    return parts + joinedList(s).filter { it !in parts }
}

/** [s]'s words with each dashed or dotted word joined ("Pop-ups that confirm" = "popups", "that", "confirm"). */
private fun joinedList(s: String): List<String> =
    s.lowercase().split(Regex("\\s+")).map { w -> w.filter { it.isLetterOrDigit() } }.filter { it.isNotEmpty() }

/** [joinedList] as one line, for the "title starts with the typed words" rank. */
private fun joinedWords(s: String): String = joinedList(s).joinToString(" ")

/** 1.5-beta3 (H-GH F4): how well sheet [h] holds the [typed] words: +2 when two or more start words in a row in one paragraph
 *  ("sync app" in "your own sync app provides it"), +1 when each is a whole word there. "sync app" found "Syncthing" and
 *  "applies" in Sleep's sheets before Automatic backups. */
internal fun helpScore(typed: List<String>, h: HelpHit): Int {
    val inARow = typed.size > 1 && h.paras.any { p -> p.indices.any { i -> typed.indices.all { k -> p.getOrNull(i + k)?.startsWith(typed[k]) == true } } }
    return (if (inARow) 2 else 0) + (if (typed.all { it in h.words }) 1 else 0)
}
