package uk.gorim.pillguard

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** Single source of truth, persisted as JSON in SharedPreferences. */
class Store private constructor(ctx: Context) {
    private val prefs: SharedPreferences = ctx.applicationContext.getSharedPreferences("pillguard", Context.MODE_PRIVATE)

    companion object {
        @Volatile private var instance: Store? = null
        fun get(ctx: Context): Store = instance ?: synchronized(this) { instance ?: Store(ctx).also { instance = it } }

        const val QR_PREFIX = "PILLGUARD:"
        private const val K_SETTINGS = "settings"
        private const val K_RECORDS = "records"
        private const val K_MEALS = "meals"
        private const val K_LOG = "log"
        private const val K_RINGING = "ringing"
        private const val K_SNOOZE_UNTIL = "snoozeUntil"
        private const val K_SETUP_DONE = "setupDone"

        fun newSecret(): String {
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val rnd = SecureRandom()
            return (1..12).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        }
    }

    // ---- settings ----
    /** Parsed once and kept: settings are read many times per screen refresh and per alarm tick. */
    @Volatile private var cached: Settings? = null

    var settings: Settings
        get() {
            cached?.let { return it }
            val s = prefs.getString(K_SETTINGS, null)
            // Only mint a secret when one is actually missing — this used to run SecureRandom on
            // every single read of the settings.
            var parsed = if (s == null) Settings.defaults(newSecret()) else Settings.fromJson(JSONObject(s), "")
            if (parsed.qrSecret.isEmpty()) parsed = parsed.copy(qrSecret = newSecret())
            if (s == null || JSONObject(s).optString("qrSecret", "").isEmpty()) {
                prefs.edit().putString(K_SETTINGS, parsed.toJson().toString()).apply()
            }
            cached = parsed
            return parsed
        }
        set(v) {
            cached = v
            prefs.edit().putString(K_SETTINGS, v.toJson().toString()).apply()
        }

    /** One-off default changes carried across to installs that already have settings saved. */
    fun migrate() {
        if (!prefs.getBoolean("mig_alert15", false)) {
            val s = settings
            if (s.alertAfterMin == 30) settings = s.copy(alertAfterMin = 15)
            prefs.edit().putBoolean("mig_alert15", true).apply()
        }
        // Two minutes was not long enough to fetch the pills and get back to the phone.
        if (!prefs.getBoolean("mig_rering3", false)) {
            val s = settings
            if (s.reRingMin == 2) settings = s.copy(reRingMin = 3)
            prefs.edit().putBoolean("mig_rering3", true).apply()
        }
        // The last dose of the day is a different set of pills. Existing installs have no night
        // flag, so mark the one called "Night" — or, failing that, anything from 21:00 onwards.
        if (!prefs.getBoolean("mig_nightdose", false)) {
            val s = settings
            if (s.doseTimes.none { it.night }) {
                val byLabel = s.doseTimes.any { it.label.trim().equals("Night", ignoreCase = true) }
                val marked = s.doseTimes.map {
                    val isNight = if (byLabel) it.label.trim().equals("Night", ignoreCase = true)
                    else it.minuteOfDay >= 21 * 60
                    if (isNight) it.copy(night = true) else it
                }
                if (marked.any { it.night }) {
                    settings = s.copy(doseTimes = marked)
                    log("Night pills split out: ${marked.filter { it.night }.joinToString { it.label }}")
                }
            }
            prefs.edit().putBoolean("mig_nightdose", true).apply()
        }
        // The first dose of the day is taken with his carer beside him and the pills already to
        // hand, and scanning is hardest first thing. One tap clears it instead.
        if (!prefs.getBoolean("mig_noscanfirst", false)) {
            val s = settings
            if (s.doseTimes.none { it.noScan }) {
                val first = s.doseTimes.minByOrNull { it.minuteOfDay }
                if (first != null) {
                    settings = s.copy(doseTimes = s.doseTimes.map {
                        if (it === first) it.copy(noScan = true) else it
                    })
                    log("${first.label} dose no longer needs a scan")
                }
            }
            prefs.edit().putBoolean("mig_noscanfirst", true).apply()
        }
    }

    val qrPayload: String get() = QR_PREFIX + settings.qrSecret

    /** The night code, which is the daytime one until a separate one is set up. */
    val nightQrPayload: String
        get() = QR_PREFIX + settings.nightQrSecret.ifEmpty { settings.qrSecret }

    val hasSeparateNightQr: Boolean get() = settings.nightQrSecret.isNotEmpty()

    fun matchesQr(text: String?): Boolean = text != null && text.trim() == qrPayload

    fun matchesNightQr(text: String?): Boolean = text != null && text.trim() == nightQrPayload

    /** True if [key] is a night dose — a different container, possibly with its own code. */
    fun isNightKey(key: String?): Boolean {
        val idx = key?.substringAfter('#')?.toIntOrNull() ?: return false
        return settings.doseTimes.getOrNull(idx)?.night == true
    }

    /** True if [key] is a dose that is confirmed with a tap rather than a scan. */
    fun isNoScanKey(key: String?): Boolean {
        val idx = key?.substringAfter('#')?.toIntOrNull() ?: return false
        return settings.doseTimes.getOrNull(idx)?.noScan == true
    }

    /** The code this particular dose expects: the night one for night doses, otherwise the daytime one. */
    fun payloadFor(key: String?): String = if (isNightKey(key)) nightQrPayload else qrPayload

    fun matchesQrFor(key: String?, text: String?): Boolean = text != null && text.trim() == payloadFor(key)

    /** Any PillGuard code the app currently knows, whichever container it came from. */
    fun matchesAnyQr(text: String?): Boolean = matchesQr(text) || matchesNightQr(text)

    // ---- "I'm going out" ----

    /** Everything stays silent until this instant. 0 = not out. */
    var quietUntil: Long
        get() = prefs.getLong("quietUntil", 0)
        set(v) = prefs.edit().putLong("quietUntil", v).apply()

    val isQuiet: Boolean get() = quietUntil > System.currentTimeMillis()

    /** Marks a dose that going out moved, so coming back early can put it back. */
    private val goingOutReason = "going out"

    data class GoingOut(
        val until: Long,
        /** Doses inside the window, and the time each is moved to. */
        val doses: List<Pair<DoseInstance, Long>>,
        val meals: List<String>,
        /** Already overdue when he left: not moved, just silent until he is back. */
        val waiting: List<DoseInstance>,
    )

    /**
     * What would be silenced by going out for [hours], without changing anything yet — so he can be
     * told what he is about to switch off before he switches it off.
     */
    fun goingOutPreview(hours: Int = settings.goingOutHours, now: Long = System.currentTimeMillis()): GoingOut {
        val until = now + hours * 3_600_000L
        val pending = engine().window(now).filter { it.status == DoseStatus.PENDING }
        // Doses that fall due while he is out get moved to the end of the window. One that is
        // ALREADY overdue is left exactly where it is: it is a dose he still owes, and quietly
        // rewriting its time (and everything after it) would hide that. It simply stays silent.
        val waiting = pending.filter { it.effectiveMillis < now }.sortedBy { it.effectiveMillis }
        val doses = pending
            .filter { it.effectiveMillis in now until until }
            .sortedBy { it.effectiveMillis }
        // Space them out if two would land on top of each other at the end of the window.
        val moved = doses.mapIndexed { i, d -> d to until + i * 60 * 60_000L }
        val meals = if (!settings.mealsEnabled) emptyList() else {
            val today = TimeFmt.dateOf(now)
            settings.meals.mapIndexedNotNull { i, m ->
                val at = TimeFmt.millisOf(today, m.minuteOfDay)
                if (at in now until until && mealLogic().isDone(today, i, m, now).not())
                    "${m.label} reminder (${TimeFmt.minuteOfDay(m.minuteOfDay)})" else null
            }
        }
        return GoingOut(until, moved, meals, waiting)
    }

    /** Starts the quiet window and moves the doses inside it to the end of it. */
    fun startGoingOut(hours: Int = settings.goingOutHours): GoingOut {
        val plan = goingOutPreview(hours)
        quietUntil = plan.until
        plan.doses.forEach { (d, newTime) ->
            updateRecord(d.key) { it.copy(shiftedTo = newTime, shiftReason = goingOutReason) }
            log("${d.label} dose moved ${TimeFmt.hm(d.effectiveMillis)} → ${TimeFmt.hm(newTime)} (going out)")
        }
        plan.meals.forEach { log("$it silenced (going out)") }
        log("Going out — everything quiet until ${TimeFmt.hm(plan.until)}")
        return plan
    }

    /**
     * "Longer" while already out: pushes the end of the window back and takes the doses with it —
     * both the ones it has already deferred and any that the extra time now covers.
     */
    fun extendGoingOut(extraHours: Int = 1): GoingOut {
        val now = System.currentTimeMillis()
        val until = maxOf(quietUntil, now) + extraHours * 3_600_000L
        quietUntil = until
        val window = engine().window(now)
        val deferredKeys = records.values
            .filter { it.shiftReason == goingOutReason && it.takenAt == 0L }
            .map { it.key }.toSet()
        // Already deferred doses ride along; anything the extra hour now covers joins them.
        val riding = window.filter { it.key in deferredKeys && it.status == DoseStatus.PENDING }
        val fresh = window.filter {
            it.status == DoseStatus.PENDING && it.key !in deferredKeys && it.effectiveMillis in now until until
        }
        val moved = (riding + fresh).sortedBy { it.scheduledMillis }
            .mapIndexed { i, d -> d to until + i * 60 * 60_000L }
        moved.forEach { (d, t) ->
            updateRecord(d.key) { it.copy(shiftedTo = t, shiftReason = goingOutReason) }
        }
        log("Going out extended — quiet until ${TimeFmt.hm(until)}")
        return GoingOut(until, moved, emptyList(), emptyList())
    }

    /** Back early: the quiet ends now and any dose it moved goes back to its own time. */
    fun endGoingOut() {
        quietUntil = 0
        records.values.filter { it.shiftReason == goingOutReason && it.takenAt == 0L }
            .forEach { r -> updateRecord(r.key) { it.copy(shiftedTo = 0, shiftReason = "") } }
        log("Back home — alarms back on")
    }

    var setupDone: Boolean
        get() = prefs.getBoolean(K_SETUP_DONE, false)
        set(v) = prefs.edit().putBoolean(K_SETUP_DONE, v).apply()

    // ---- dose records ----
    val records: Map<String, DoseRecord>
        get() {
            val s = prefs.getString(K_RECORDS, null) ?: return emptyMap()
            val arr = JSONArray(s)
            val m = HashMap<String, DoseRecord>()
            for (i in 0 until arr.length()) {
                val r = DoseRecord.fromJson(arr.getJSONObject(i)); m[r.key] = r
            }
            return m
        }

    private fun saveRecords(m: Map<String, DoseRecord>) {
        // Keep the store small: drop records older than 60 days.
        val cutoff = System.currentTimeMillis() - 60L * 24 * 3600_000
        val arr = JSONArray()
        m.values.filter { r ->
            val date = r.key.substringBefore('#')
            runCatching { java.time.LocalDate.parse(date) }.getOrNull()?.let {
                TimeFmt.millisOf(it, 0) > cutoff
            } ?: true
        }.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(K_RECORDS, arr.toString()).apply()
    }

    fun updateRecord(key: String, f: (DoseRecord) -> DoseRecord) {
        val m = HashMap(records)
        m[key] = f(m[key] ?: DoseRecord(key))
        saveRecords(m)
    }

    val startedAt: Long
        get() {
            val v = prefs.getLong("startedAt", 0)
            if (v > 0) return v
            val now = System.currentTimeMillis()
            prefs.edit().putLong("startedAt", now).apply()
            return now
        }

    fun engine() = Engine(settings, records, startedAt)

    // ---- meal reminders ----
    val stoppedMeals: Set<String>
        get() = prefs.getStringSet("stoppedMeals", emptySet()) ?: emptySet()

    fun stopMeal(key: String) {
        // Keep only today's/tomorrow's keys so the set doesn't grow forever.
        val today = TimeFmt.dateOf(System.currentTimeMillis()).toString()
        val keep = stoppedMeals.filter { it >= today }.toMutableSet()
        keep += key
        prefs.edit().putStringSet("stoppedMeals", keep).apply()
        log("${key.substringAfter('#').toIntOrNull()?.let { settings.meals.getOrNull(it)?.label } ?: "Meal"} reminder stopped for today")
    }

    fun mealLogic() = MealLogic(settings, engine(), meals, stoppedMeals)

    // ---- ringing state ----
    var ringingKey: String?
        get() = prefs.getString(K_RINGING, null)
        set(v) = prefs.edit().putString(K_RINGING, v).apply()

    var snoozeUntil: Long
        get() = prefs.getLong(K_SNOOZE_UNTIL, 0)
        set(v) = prefs.edit().putLong(K_SNOOZE_UNTIL, v).apply()

    // ---- meals ----
    val meals: List<Meal>
        get() {
            val s = prefs.getString(K_MEALS, null) ?: return emptyList()
            val arr = JSONArray(s)
            return (0 until arr.length()).map { Meal.fromJson(arr.getJSONObject(it)) }
        }

    fun addMeal(m: Meal) {
        val cutoff = System.currentTimeMillis() - 60L * 24 * 3600_000
        val arr = JSONArray()
        (meals + m).filter { it.atMillis > cutoff }.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(K_MEALS, arr.toString()).apply()
    }

    // ---- log ----
    val log: List<LogEntry>
        get() {
            val s = prefs.getString(K_LOG, null) ?: return emptyList()
            val arr = JSONArray(s)
            return (0 until arr.length()).map { LogEntry.fromJson(arr.getJSONObject(it)) }
        }

    fun log(text: String, at: Long = System.currentTimeMillis()) {
        val all = (log + LogEntry(at, text)).takeLast(1000)
        val arr = JSONArray(); all.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(K_LOG, arr.toString()).apply()
    }

    // ---- high-level actions ----

    fun markTaken(key: String, method: String, at: Long = System.currentTimeMillis()) {
        updateRecord(key) { it.copy(takenAt = at, method = method, missed = false) }
        if (ringingKey == key) { ringingKey = null; snoozeUntil = 0 }
        val label = labelFor(key)
        log("$label dose taken (${Methods.describe(method)})", at)
    }

    /** Undo a confirmation (accidental scan / override): the dose becomes pending again and the alarm re-arms. */
    fun unmarkTaken(key: String) {
        updateRecord(key) { it.copy(takenAt = 0, method = "", missed = false, alerted = false) }
        log("${labelFor(key)} dose confirmation undone by carer — alarm re-enabled")
    }

    /**
     * Red-triangle delay: pushes this dose [minutes] on from now, at most [DoseRecord.MAX_DELAYS]
     * times. Returns the new time, or null if the limit is already reached.
     */
    fun delayDose(key: String, minutes: Int = DoseRecord.DELAY_MIN): Long? {
        val used = records[key]?.delays ?: 0
        if (used >= DoseRecord.MAX_DELAYS) return null
        val newTime = System.currentTimeMillis() + minutes * 60_000L
        updateRecord(key) {
            it.copy(shiftedTo = newTime, shiftReason = "delayed $minutes min by user (${used + 1})", delays = used + 1)
        }
        if (ringingKey == key) { ringingKey = null; snoozeUntil = 0 }
        log("${labelFor(key)} dose delayed $minutes min to ${TimeFmt.hm(newTime)} (delay ${used + 1} of ${DoseRecord.MAX_DELAYS})")
        return newTime
    }

    fun markMissed(key: String) {
        updateRecord(key) { if (it.takenAt > 0) it else it.copy(missed = true) }
        log("${labelFor(key)} dose MISSED")
    }

    fun recordSnooze(key: String, minutes: Int, auto: Boolean) {
        updateRecord(key) { it.copy(snoozes = it.snoozes + 1) }
        snoozeUntil = System.currentTimeMillis() + minutes * 60_000L
        log("${labelFor(key)} alarm quiet for $minutes min (${if (auto) "no response" else "going to get the pill"})")
    }

    /** Records a meal and shifts the next dose if needed. Returns the shifted dose and new time, or null. */
    fun recordMeal(ateAt: Long): Pair<DoseInstance, Long>? {
        addMeal(Meal(ateAt))
        log("Ate something at ${TimeFmt.hm(ateAt)}", ateAt)
        val shift = engine().mealShift(ateAt, System.currentTimeMillis()) ?: return null
        val (dose, newTime) = shift
        updateRecord(dose.key) { it.copy(shiftedTo = newTime, shiftReason = "ate at ${TimeFmt.hm(ateAt)}") }
        log("${dose.label} dose moved ${TimeFmt.hm(dose.effectiveMillis)} → ${TimeFmt.hm(newTime)} (ate at ${TimeFmt.hm(ateAt)})")
        return shift
    }

    fun labelFor(key: String): String {
        val idx = key.substringAfter('#').toIntOrNull() ?: return "Dose"
        return settings.doseTimes.getOrNull(idx)?.label ?: "Dose"
    }
}
