package app.wayfinder

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration

/**
 * 1.5-beta3 step K (F28): the language Wayfinder shows its words in. The one source of truth is Android's
 * per-app language (Android 13: LocaleManager, which Android's Settings › Apps › Wayfinder › Language also sets;
 * res/xml/locales_config.xml lists what ships). Before Android 13 there is none: the choice is the thor_settings key
 * [PREF] (new; backups carry thor_settings whole).
 *
 * With no language picked, the device's own language decides (a Thor in Chinese shows Chinese, one in another language
 * shows English): [LangRules.choose] is given the system locales. The translations are Android string resources
 * (res/values-<tag>/strings.xml, see [L10nRes]); the gettext PO files that used to live in assets/lang/ are gone. With
 * none shipped, More › Language lists English.
 */
object AppLanguage {
    /** Before Android 13 only: the language picked (a tag; absent = follow the device's language). */
    const val PREF = "app_language"

    /** A language of the list: its tag ("en", "zh-Hans"), its own name, the share of the template it translates. */
    class Lang(val tag: String, val name: String, val share: Float) { val partial: Boolean get() = share < LangRules.FULL }

    @Volatile private var appCtx: Context? = null
    /** The tags of the translations shipped (file names; nothing parsed). */
    @Volatile var shipped: List<String> = emptyList()
        private set

    /** Once per process (AppSettings.init): the shipped list, the language picked, its catalogue; and Android's changes of it. */
    fun init(ctx: Context) {
        if (appCtx != null) return
        val a = ctx.applicationContext ?: ctx
        appCtx = a
        shipped = L10nRes.tags
        L10n.onChange = { app.wayfinder.ui.LangState.bump() }
        apply(a)
        // Android's Settings page can change it while Wayfinder runs: the change arrives as a configuration change
        runCatching {
            a.registerComponentCallbacks(object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) { apply(a) }
                @Deprecated("Deprecated in Java") override fun onLowMemory() {}
            })
        }
    }

    /** The app's own language list (Android's per-app language; empty = none picked). Never the device's languages. */
    fun appTags(ctx: Context): List<String> {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            val l = runCatching { ctx.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales }.getOrNull()
                ?: return emptyList()
            return (0 until l.size()).map { l[it].toLanguageTag() }
        }
        return listOfNotNull(prefs(ctx).getString(PREF, null))
    }

    /** The device's own languages (its system locales) as tags, in the user's order; the fallback when none is picked. */
    private fun deviceTags(ctx: Context): List<String> {
        val list = if (android.os.Build.VERSION.SDK_INT >= 33)
            runCatching { ctx.getSystemService(android.app.LocaleManager::class.java)?.systemLocales }.getOrNull()
        else null
        val locales = list ?: android.content.res.Resources.getSystem().configuration.locales
        return (0 until locales.size()).map { locales[it].toLanguageTag() }
    }

    /** The language picked now: [L10n.ENGLISH] or a shipped tag. */
    val current: String get() = L10n.language

    /** Loads the language [appTags] means, else the device's language; English when neither matches. */
    fun apply(ctx: Context) {
        val picked = runCatching { appTags(ctx) }.getOrDefault(emptyList())
        val tag = LangRules.choose(if (picked.isEmpty()) deviceTags(ctx) else picked, shipped)
        if (tag == null) { L10n.use(null); return }
        if (tag == L10n.language) return
        val t0 = android.os.SystemClock.elapsedRealtime()
        val cat = L10nRes.catalogue(ctx, tag)
        L10n.use(cat)
        // 1.5-beta4 (D#128 F7): it runs on the main thread at every process start with a language picked; over the budget
        // it is a warning (a release build keeps it: no names, only the language, the count and the time)
        val ms = android.os.SystemClock.elapsedRealtime() - t0
        if (ms > LOAD_BUDGET_MS) android.util.Log.w(TAG, "language $tag: ${cat?.count ?: 0} entries loaded in $ms ms (budget $LOAD_BUDGET_MS)")
        else android.util.Log.i(TAG, "language $tag: ${cat?.count ?: 0} entries loaded in $ms ms")
    }

    private const val TAG = "WfLang"
    /** 1.5-beta4 (D#128 F7): what loading a language may take on the main thread before it moves to a background thread
     *  (measured on the Thor first). */
    const val LOAD_BUDGET_MS = 50L

    /** The list, made once (the APK's files don't change while it runs; More's row reads it at every redraw). */
    @Volatile private var listed: List<Lang>? = null

    /** English, then each shipped translation by its own name ("简体中文"); their names are never translated. */
    fun languages(ctx: Context): List<Lang> = listed ?: list(ctx).also { listed = it }

    private fun list(ctx: Context): List<Lang> {
        val out = arrayListOf(Lang(L10n.ENGLISH, L10n.ENGLISH_NAME, 1f))
        for (tag in L10nRes.tags) {
            // The full string inventory isn't all migrated to resources yet; report complete for now (L10nRes grows).
            out += Lang(tag, L10nRes.name(tag), 1f)
        }
        L10n.keepNames(out.map { it.name })
        return out
    }

    /** [tag]'s name in itself (Android's locale data). */
    fun ownName(tag: String): String = java.util.Locale.forLanguageTag(tag).let { l -> l.getDisplayName(l).replaceFirstChar { it.titlecase(l) } }

    /** The user picks [tag] (More › Language): English and unknown tags are set as English, a shipped tag as itself. */
    fun pick(ctx: Context, tag: String) {
        val resolved = if (tag == L10n.ENGLISH || tag !in shipped) L10n.ENGLISH else tag
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            runCatching {
                ctx.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales =
                    android.os.LocaleList.forLanguageTags(resolved)
            }
        } else prefs(ctx).edit().putString(PREF, resolved).apply()
        apply(ctx)
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("thor_settings", Context.MODE_PRIVATE)
}