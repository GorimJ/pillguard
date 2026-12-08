package uk.gorim.pillguard

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract

/** Full-screen alarm UI shown over the lock screen. */
class AlarmActivity : AppCompatActivity() {
    private var key: String? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var countdown: Runnable? = null
    /** True while the confirm screen is still holding — Back is ignored during this. */
    private var confirmHeld = false
    private var quietTick: Runnable? = null
    private var screenOff: Runnable? = null
    /** The dose time, kept so it can go back in place when the "Take pills now" spell is over. */
    private var timeText: String = ""
    /** This slot is cleared with one tap instead of the container's code. */
    private var noScan = false

    companion object {
        /** Seconds the "yes" is held before it can be pressed. */
        const val DELAY_CONFIRM_HOLD_S = 3
        /** Seconds the alarm screen forces the display to stay awake. */
        const val SCREEN_ON_SECONDS = 120
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val store = Store.get(this)
        val k = key ?: return@registerForActivityResult
        val test = k == AlarmScheduler.TEST_KEY
        when {
            result.contents == null -> Unit // cancelled; keep ringing
            // A night dose wants the night container's code, if a separate one has been set up.
            if (test) store.matchesAnyQr(result.contents) else store.matchesQrFor(k, result.contents) ->
                confirm(k, Methods.SCAN)
            store.matchesAnyQr(result.contents) -> {
                store.log("${store.labelFor(k)} dose: wrong container scanned")
                Ui.toast(
                    this,
                    if (store.isNightKey(k)) "That's the daytime pills. Scan the night container."
                    else "That's the night pills. Scan the daytime container."
                )
            }
            else -> Ui.toast(this, "That's not the medication QR code. Try again.")
        }
    }

    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanLauncher.launch(Ui.scanOptions(scanPrompt()))
        else Ui.toast(this, "Camera permission is needed to scan the QR code.")
    }

    /** Names the container when the night pills carry a code of their own. */
    private fun scanPrompt(): String {
        val store = Store.get(this)
        if (!store.hasSeparateNightQr) return "Scan the code on the pill container to confirm done"
        return if (store.isNightKey(key)) "Scan the code on the NIGHT container to confirm done"
        else "Scan the code on the DAYTIME container to confirm done"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true); setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        keepScreenOnBriefly()
        setContentView(R.layout.activity_alarm)

        findViewById<Button>(R.id.btnTaking).setOnClickListener {
            // A no-scan slot is confirmed where he is standing; no camera, no second step.
            if (noScan) { key?.let { k -> confirm(k, Methods.TAP) }; return@setOnClickListener }
            reprieve()
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                scanLauncher.launch(Ui.scanOptions(scanPrompt()))
            else cameraPermission.launch(android.Manifest.permission.CAMERA)
        }
        findViewById<Button>(R.id.btnGoing).setOnClickListener {
            val mins = Store.get(this).settings.reRingMin
            startService(Intent(this, AlarmService::class.java).setAction(AlarmService.ACTION_SNOOZE))
            // Stay on screen: he needs the Done button in front of him when he gets back with the
            // container. Drive the countdown from our own clock — the service writes snoozeUntil a
            // moment later, and reading it straight away finds the old value and ends it at once.
            showQuietCountdown(System.currentTimeMillis() + mins * 60_000L)
        }
        findViewById<android.widget.ImageButton>(R.id.btnDelay).setOnClickListener { confirmDelay() }
        findViewById<Button>(R.id.btnOverride).setOnClickListener {
            Ui.askPin(this, "Carer override — enter PIN") { key?.let { k -> confirm(k, Methods.OVERRIDE) } }
        }
        bind(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        keepScreenOnBriefly()
        bind(intent)
    }

    /**
     * The screen stays lit long enough to be noticed and acted on, then goes to sleep normally.
     * It used to be held on for as long as the alarm was up, which on an unanswered dose meant a
     * screen burning at full brightness for an hour while the phone sat in another room.
     */
    private fun keepScreenOnBriefly() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        screenOff?.let { handler.removeCallbacks(it) }
        val r = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        screenOff = r
        handler.postDelayed(r, SCREEN_ON_SECONDS * 1_000L)
    }

    private fun bind(intent: Intent?) {
        val store = Store.get(this)
        key = intent?.getStringExtra(AlarmScheduler.EXTRA_KEY) ?: store.ringingKey
        val k = key
        if (k == AlarmScheduler.TEST_KEY) {
            noScan = false
            timeText = TimeFmt.hm(System.currentTimeMillis())
            findViewById<TextView>(R.id.alarmTime).text = timeText
            // The triangle stays: a test you cannot rehearse the delay on is not much of a test.
            findViewById<android.widget.ImageButton>(R.id.btnDelay).alpha = 1f
            return
        }
        val inst = k?.let { kk -> store.engine().window(System.currentTimeMillis()).firstOrNull { it.key == kk } }
        if (k == null || inst == null || inst.status != DoseStatus.PENDING) { finish(); return }
        timeText = TimeFmt.hm(inst.effectiveMillis)
        findViewById<TextView>(R.id.alarmTime).text = timeText
        noScan = inst.noScan
        applyNightTint(inst.night)
        if (store.snoozeUntil > System.currentTimeMillis()) showQuietCountdown(store.snoozeUntil)
        else if (quietTick == null) endQuietCountdown()
        // Fade the triangle once both delays are used, rather than hiding it — a control that
        // vanishes mid-alarm is more confusing than one that says no.
        findViewById<android.widget.ImageButton>(R.id.btnDelay).alpha = if (inst.canDelay) 1f else 0.35f
    }

    override fun onResume() {
        super.onResume()
        // If the dose was confirmed elsewhere (e.g. from the main screen) close this screen.
        val k = key ?: return
        // Nothing ringing (auto-snoozed, or confirmed elsewhere) → nothing to show.
        if (AlarmService.ringingKey == null) { finish(); return }
        if (k == AlarmScheduler.TEST_KEY) return
        val inst = Store.get(this).engine().window(System.currentTimeMillis()).firstOrNull { it.key == k }
        if (inst == null || inst.status != DoseStatus.PENDING) { finish(); return }
        // Pick the countdown back up if it was stopped while the screen was off — and if it ran
        // out meanwhile (the alarm is ringing again), put the screen back the way it rings.
        val until = Store.get(this).snoozeUntil
        if (quietTick == null) {
            if (until > System.currentTimeMillis()) showQuietCountdown(until) else endQuietCountdown()
        }
    }

    override fun onStop() {
        super.onStop()
        // Nothing to update while the screen is off; the service is what keeps time.
        quietTick?.let { handler.removeCallbacks(it) }
        quietTick = null
    }

    /**
     * While the alarm is quiet after "Get pill", the screen stops telling him what time the dose
     * was and tells him what to do instead: a spinner over "Take pills now". The Get pill button
     * becomes a live countdown, and Scan becomes "Done", which is what he is about to be.
     * When the quiet runs out the alarm restarts and the screen goes back to the time.
     */
    private fun showQuietCountdown(until: Long) {
        val going = findViewById<Button>(R.id.btnGoing)
        val bar = findViewById<android.widget.LinearLayout>(R.id.waitingBar)
        quietTick?.let { handler.removeCallbacks(it) }

        bar.visibility = android.view.View.VISIBLE
        val time = findViewById<TextView>(R.id.alarmTime)
        time.text = "Take pills now"
        time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 60f)
        findViewById<Button>(R.id.btnTaking).text = "Done"
        going.isEnabled = false
        going.backgroundTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, R.color.btn_waiting_bg))
        going.setTextColor(ContextCompat.getColor(this, R.color.white))

        val tick = object : Runnable {
            override fun run() {
                val left = until - System.currentTimeMillis()
                if (left > 0) {
                    val total = ((left + 999) / 1000).toInt()
                    going.text = String.format("%d:%02d", total / 60, total % 60)
                    handler.postDelayed(this, 1_000)
                } else {
                    endQuietCountdown()
                }
            }
        }
        quietTick = tick
        handler.post(tick)
    }

    private fun endQuietCountdown() {
        quietTick?.let { handler.removeCallbacks(it) }
        quietTick = null
        findViewById<android.widget.LinearLayout>(R.id.waitingBar).visibility = android.view.View.GONE
        val time = findViewById<TextView>(R.id.alarmTime)
        time.text = timeText
        time.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 88f)
        findViewById<Button>(R.id.btnTaking).text = takingLabel()
        val going = findViewById<Button>(R.id.btnGoing)
        going.isEnabled = true
        going.backgroundTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, R.color.btn_primary_bg))
        going.setTextColor(ContextCompat.getColor(this, R.color.btn_primary_text))
        going.text = "Get pill"
    }

    /** "Scan" where the container's code is required, "Taken" where a tap is enough. */
    private fun takingLabel() = if (noScan) "Taken" else "Scan"

    /**
     * Same screen, different tint: violet for the night pills. The word "Night pills" appears with
     * it — the tint alone would be no help if violet and blue look alike to him.
     */
    private fun applyNightTint(night: Boolean) {
        val bg = ContextCompat.getColor(this, if (night) R.color.night_alarm_bg else R.color.pill_alarm_bg)
        findViewById<android.view.View>(R.id.alarmRoot).setBackgroundColor(bg)
        findViewById<android.widget.LinearLayout>(R.id.delayConfirm).setBackgroundColor(bg)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        findViewById<TextView>(R.id.alarmKind).visibility =
            if (night) android.view.View.VISIBLE else android.view.View.GONE
        // The Scan button is white; its text picks up the screen's colour so the pair stays legible.
        val alt = ContextCompat.getColor(this, if (night) R.color.btn_alt_text_night else R.color.btn_alt_text_pill)
        val taking = findViewById<Button>(R.id.btnTaking)
        taking.setTextColor(alt)
        if (quietTick == null) taking.text = takingLabel()
        findViewById<Button>(R.id.btnDelayNo).setTextColor(alt)
    }

    /** Silences the alarm for a minute so he can act without the noise (appointment, cinema). */
    private fun reprieve() {
        startService(
            Intent(this, AlarmService::class.java)
                .setAction(AlarmService.ACTION_PAUSE)
                .putExtra(AlarmService.EXTRA_PAUSE_SECONDS, AlarmService.DEFAULT_PAUSE_SECONDS)
        )
    }

    /**
     * Red triangle: puts the dose off by DoseRecord.DELAY_MIN minutes, twice at most, and the carer
     * is told loudly each time. Every figure on this screen comes from that one constant.
     */
    private fun confirmDelay() {
        val k = key ?: return
        val store = Store.get(this)
        val now = System.currentTimeMillis()
        val isTest = k == AlarmScheduler.TEST_KEY
        val inst = if (isTest) null else store.engine().window(now).firstOrNull { it.key == k } ?: return

        reprieve()
        val panel = findViewById<android.widget.LinearLayout>(R.id.delayConfirm)
        val yes = findViewById<Button>(R.id.btnDelayYes)
        val no = findViewById<Button>(R.id.btnDelayNo)

        if (isTest) {
            findViewById<TextView>(R.id.delayNewTime).text = "This is only a test"
            findViewById<TextView>(R.id.delayCount).text =
                "On a real alarm this puts the pills off ${DoseRecord.DELAY_MIN} minutes and tells your carer. Nothing happens now."
            yes.visibility = android.view.View.VISIBLE
            no.text = "No, keep it"
            no.setOnClickListener { hideDelayPanel() }
            panel.visibility = android.view.View.VISIBLE
            holdThenEnable(yes) {
                hideDelayPanel()
                AlarmScheduler.cancelTest(this)
                Ui.toast(this, "Test alarm cleared — the delay works.")
                finish()
            }
            return
        }

        if (!inst!!.canDelay) {
            findViewById<TextView>(R.id.delayNewTime).text = "Already put off twice"
            findViewById<TextView>(R.id.delayCount).text = "Please take your pills, or ask your carer."
            yes.visibility = android.view.View.GONE
            no.text = "Back to the alarm"
            no.setOnClickListener { hideDelayPanel() }
            confirmHeld = false
            panel.visibility = android.view.View.VISIBLE
            return
        }

        val newTime = now + DoseRecord.DELAY_MIN * 60_000L
        findViewById<TextView>(R.id.delayNewTime).text = "Alarm comes back at ${TimeFmt.hm(newTime)}"
        findViewById<TextView>(R.id.delayCount).text =
            "Delay ${inst.delays + 1} of ${DoseRecord.MAX_DELAYS}. Your carer will be told."
        yes.visibility = android.view.View.VISIBLE
        no.text = "No, keep it"
        no.setOnClickListener { hideDelayPanel() }
        panel.visibility = android.view.View.VISIBLE

        holdThenEnable(yes) { hideDelayPanel(); doDelay(k) }
    }

    /** Holds a button disabled for a few seconds, counting down on its own label, then arms it. */
    private fun holdThenEnable(yes: Button, onPress: () -> Unit) {
        yes.isEnabled = false
        yes.alpha = 0.4f
        confirmHeld = true
        yes.setOnClickListener { onPress() }
        countdown?.let { handler.removeCallbacks(it) }
        var left = DELAY_CONFIRM_HOLD_S
        val tick = object : Runnable {
            override fun run() {
                if (left > 0) {
                    yes.text = "Yes — wait $left"
                    left--
                    handler.postDelayed(this, 1_000)
                } else {
                    yes.text = "Yes, put it off"
                    yes.isEnabled = true
                    yes.alpha = 1f
                    confirmHeld = false
                }
            }
        }
        countdown = tick
        handler.post(tick)
    }

    private fun hideDelayPanel() {
        countdown?.let { handler.removeCallbacks(it) }
        countdown = null
        confirmHeld = false
        findViewById<android.widget.LinearLayout>(R.id.delayConfirm).visibility = android.view.View.GONE
    }

    private fun doDelay(k: String) {
        val store = Store.get(this)
        val before = store.engine().window(System.currentTimeMillis()).firstOrNull { it.key == k }
        val newTime = store.delayDose(k) ?: return
        val clash = before?.let { store.engine().crowdsFollowing(it, newTime, System.currentTimeMillis()) }
        Alerts.onDelayed(this, k, newTime, (before?.delays ?: 0) + 1, clash)
        startService(Intent(this, AlarmService::class.java).setAction(AlarmService.ACTION_STOP))
        AlarmScheduler.reschedule(this)
        Ui.toast(this, "Alarm moved to ${TimeFmt.hm(newTime)}")
        finish()
    }

    private fun confirm(k: String, method: String) {
        val store = Store.get(this)
        if (k == AlarmScheduler.TEST_KEY) {
            startService(Intent(this, AlarmService::class.java).setAction(AlarmService.ACTION_STOP))
            Ui.toast(this, "Test alarm cleared (${Methods.describe(method)}).")
            finish(); return
        }
        store.markTaken(k, method)
        Alerts.onTaken(this, k, method)
        startService(Intent(this, AlarmService::class.java).setAction(AlarmService.ACTION_STOP))
        AlarmScheduler.reschedule(this)
        val s = store.settings
        Ui.toast(this, "Medication taken. Don't eat until ${TimeFmt.hm(System.currentTimeMillis() + s.eatAfterMin * 60_000L)}.")
        finish()
    }

    @Suppress("MissingSuperCall")
    override fun onBackPressed() {
        val panel = findViewById<android.widget.LinearLayout>(R.id.delayConfirm)
        if (panel.visibility == android.view.View.VISIBLE) {
            // Back is deliberately inert while the choice is still held, so a panicked jab at it
            // does not bounce him straight back to a ringing alarm.
            if (!confirmHeld) hideDelayPanel()
            return
        }
        // Back does not dismiss the alarm; the alarm keeps ringing and the notification stays.
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        countdown?.let { handler.removeCallbacks(it) }
        quietTick?.let { handler.removeCallbacks(it) }
        screenOff?.let { handler.removeCallbacks(it) }
        super.onDestroy()
    }
}
