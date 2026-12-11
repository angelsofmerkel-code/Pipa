package io.github.romanvht.byedpi.autotune

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.activities.MainActivity
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.data.START_ACTION
import io.github.romanvht.byedpi.data.STOP_ACTION
import io.github.romanvht.byedpi.receiver.ServiceActionReceiver
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.TestService
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.getCmdArgs
import io.github.romanvht.byedpi.utility.getPreferences
import io.github.romanvht.byedpi.utility.getStringNotNull
import io.github.romanvht.byedpi.utility.mode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Главный экран для ТВ: крупный анимированный логотип, стильные кнопки, управление пультом (D-pad). */
class AutoActivity : AppCompatActivity() {
    private lateinit var info: TextView
    private lateinit var toggleBtn: Button
    private lateinit var stopBtn: Button
    private val animators = mutableListOf<ObjectAnimator>()
    private var styledRunning: Boolean? = null

    private enum class Style { NORMAL, ON, OFF, DANGER }

    private val vpnLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) sendAction(START_ACTION, getPreferences().mode())
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density
    private fun c(hex: String) = Color.parseColor(hex)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceManager.refresh(this)
        val prefs = getPreferences()
        if (!prefs.getBoolean(AutoKeys.INIT, false)) {
            prefs.edit(commit = true) {
                putBoolean(AutoKeys.INIT, true)
                putBoolean("autostart", true)
                putBoolean("byedpi_enable_cmd_settings", true)
            }
        }
        // Автоматики в фоне больше нет — убираем периодическую задачу, оставшуюся от старых версий.
        AutoScheduler.cancelLegacy(this)

        val pad = dp(24f).toInt()

        // ---------- левая колонка: логотип + статус ----------
        val logoSize = dp(260f).toInt()
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.pipafuck_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(logoSize, logoSize)
        }
        setupLogoAnimation(logo)
        val titleText = TextView(this).apply {
            text = "PipaFuck v2.0"
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, pad / 3)
        }
        info = TextView(this).apply {
            textSize = 16f
            setTextColor(c("#D6C9F0"))
            setLineSpacing(0f, 1.15f)
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
            addView(logo)
            addView(titleText)
            addView(info)
        }

        // ---------- правая колонка: кнопки ----------
        toggleBtn = styled("", Style.OFF, 24f) { toggle() }
        val quick = styled("Подобрать стратегию (быстро)", Style.NORMAL) { startTune(false) }
        val full = styled("Полный перебор стратегий × DNS", Style.NORMAL) { startTune(true) }
        stopBtn = styled("Остановить подбор", Style.DANGER) { AutoTuner.cancel() }
        val dnsBtn = styled("Подобрать DNS", Style.NORMAL) { tuneDns() }
        val listBtn = styled("Обновить списки стратегий", Style.NORMAL) { refreshLists() }
        val adv = styled("Расширенные настройки", Style.NORMAL) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            listOf(toggleBtn, quick, full, stopBtn, dnsBtn, listBtn, adv).forEach { addView(it) }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(c("#0B0614"))
            addView(
                ScrollView(this@AutoActivity).apply { addView(left) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 4f)
            )
            addView(
                ScrollView(this@AutoActivity).apply { addView(right) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 5f)
            )
        }
        setContentView(root)
        toggleBtn.requestFocus()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    render()
                    delay(1000)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        animators.forEach { it.start() }
    }

    override fun onPause() {
        animators.forEach { it.cancel() }
        super.onPause()
    }

    // ---------- анимация логотипа: «полёт на метле» — плавание, наклон и пульсация ----------
    private fun setupLogoAnimation(logo: ImageView) {
        fun anim(prop: String, from: Float, to: Float, ms: Long) =
            ObjectAnimator.ofFloat(logo, prop, from, to).apply {
                duration = ms
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
            }
        animators += anim("translationY", -dp(12f), dp(12f), 2300)
        animators += anim("rotation", -4f, 4f, 2900)
        animators += anim("scaleX", 0.96f, 1.05f, 1900)
        animators += anim("scaleY", 0.96f, 1.05f, 1900)
    }

    // ---------- стильные кнопки ----------
    private fun shape(c1: String, c2: String, stroke: String, strokeDp: Float) =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(c(c1), c(c2))).apply {
            cornerRadius = dp(20f)
            setStroke(dp(strokeDp).toInt(), c(stroke))
        }

    private fun applyStyle(b: Button, style: Style) {
        val (n, f, p) = when (style) {
            Style.NORMAL -> Triple(
                shape("#2B1659", "#4A22A0", "#6D3AD6", 2f),
                shape("#6D2BD9", "#B14BFF", "#FFFFFF", 4f),
                shape("#1E0F40", "#35197A", "#6D3AD6", 2f),
            )
            Style.OFF -> Triple(
                shape("#8A2BE2", "#E5239F", "#FF6AD5", 2f),
                shape("#A44BFF", "#FF4FC0", "#FFFFFF", 4f),
                shape("#5E1CA8", "#A5176F", "#FF6AD5", 2f),
            )
            Style.ON, Style.DANGER -> Triple(
                shape("#7A1020", "#C0262D", "#FF6B6B", 2f),
                shape("#B3202F", "#FF4D4D", "#FFFFFF", 4f),
                shape("#52101A", "#8A1B21", "#FF6B6B", 2f),
            )
        }
        b.background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), p)
            addState(intArrayOf(android.R.attr.state_focused), f)
            addState(intArrayOf(), n)
        }
    }

    private fun styled(label: String, style: Style, size: Float = 19f, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = size
        setAllCaps(false)
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        isFocusable = true
        gravity = Gravity.CENTER
        stateListAnimator = null
        minimumHeight = dp(64f).toInt()
        setPadding(dp(24f).toInt(), dp(14f).toInt(), dp(24f).toInt(), dp(14f).toInt())
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .also { it.topMargin = dp(12f).toInt() }
        applyStyle(this, style)
        setOnFocusChangeListener { v, hasFocus ->
            v.animate().scaleX(if (hasFocus) 1.04f else 1f).scaleY(if (hasFocus) 1.04f else 1f).setDuration(120).start()
        }
        setOnClickListener { onClick() }
    }

    private fun running() = appStatus.first == AppStatus.Running

    private fun render() {
        val prefs = getPreferences()
        val t = TestService.state.value
        val busy = t.isRunning || AutoTuner.isBusy
        val on = running()
        val sb = StringBuilder()
        sb.appendLine(if (on) "● Обход ВКЛЮЧЁН" else "○ Обход выключен")
        if (busy) {
            val p = AutoTuner.progress
            sb.appendLine("⏳ " + p.ifEmpty { "Идёт подбор…" })
            if (t.isRunning) sb.appendLine("   тест стратегии ${t.currentStrategy} из ${t.strategies.size}")
            sb.appendLine("   (на время подбора обход отключается)")
        }
        sb.appendLine("Стратегия: ${prefs.getCmdArgs()}")
        sb.appendLine("DNS: ${prefs.getStringNotNull("dns_ip", "1.1.1.1")}")
        val lf = prefs.getLong(AutoKeys.LAST_FETCH, 0L)
        sb.appendLine(
            if (lf == 0L) "Списки стратегий: ещё не загружались"
            else "Списки стратегий: ${prefs.getInt(AutoKeys.REMOTE_COUNT, 0)} шт., обновлено " +
                java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(lf))
        )
        sb.appendLine("Последний подбор: ${prefs.getString(AutoKeys.LAST_STATUS, "ещё не было")}")
        val matrix = prefs.getString(AutoKeys.MATRIX, "") ?: ""
        if (matrix.isNotEmpty()) sb.appendLine("Лучшие пары:\n$matrix")
        info.text = sb.toString()

        toggleBtn.text = if (on) "Выключить обход" else "Включить обход (натянуть)"
        if (styledRunning != on) {
            applyStyle(toggleBtn, if (on) Style.ON else Style.OFF)
            styledRunning = on
        }
        stopBtn.visibility = if (busy) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun toggle() {
        val prefs = getPreferences()
        if (running()) {
            sendAction(STOP_ACTION, appStatus.second)
        } else {
            val mode = prefs.mode()
            if (mode == Mode.VPN) {
                val intent = VpnService.prepare(this)
                if (intent != null) {
                    vpnLauncher.launch(intent)
                    return
                }
            }
            sendAction(START_ACTION, mode)
        }
    }

    private fun startTune(full: Boolean) {
        if (TestService.isRunning || AutoTuner.isBusy) {
            Toast.makeText(this, "Подбор уже идёт", Toast.LENGTH_SHORT).show()
            return
        }
        AutoScheduler.tuneNow(this, full)
        Toast.makeText(
            this,
            if (full) "Полный перебор запущен. Это может занять 15–30 минут" else "Подбор запущен. Это займёт несколько минут",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun refreshLists() {
        lifecycleScope.launch {
            val r = StrategySources.refresh(applicationContext)
            Toast.makeText(
                this@AutoActivity,
                when (r) {
                    true -> "Списки обновлены, есть новые стратегии"
                    false -> "Списки загружены, новых стратегий нет"
                    null -> "Нет доступа к источникам"
                },
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun tuneDns() {
        if (TestService.isRunning || AutoTuner.isBusy) {
            Toast.makeText(this, "Дождитесь окончания подбора", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            Toast.makeText(this@AutoActivity, "Проверяю DNS-серверы…", Toast.LENGTH_SHORT).show()
            val prefs = getPreferences()
            val p = DnsPicker.pick(prefs.getStringNotNull("dns_ip", "1.1.1.1"))
            if (p.ranking.isEmpty()) {
                Toast.makeText(this@AutoActivity, "Ни один DNS не ответил", Toast.LENGTH_LONG).show()
                return@launch
            }
            val best = p.ranking.first()
            val top3 = p.ranking.take(3).joinToString { "${it.server} ${it.ms} мс" }
            if (p.newDns != null) {
                prefs.edit(commit = true) { putString("dns_ip", p.newDns) }
                if (running()) ServiceManager.restart(applicationContext, prefs.mode())
                AutoTuner.status(applicationContext, "DNS → ${best.server} ($top3)")
                Toast.makeText(this@AutoActivity, "DNS: ${best.server}, рабочих серверов: ${p.ranking.size}", Toast.LENGTH_LONG).show()
            } else {
                AutoTuner.status(applicationContext, "DNS без изменений ($top3)")
                Toast.makeText(this@AutoActivity, "Текущий DNS уже хорош", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun sendAction(action: String, mode: Mode) {
        sendBroadcast(
            Intent(this, ServiceActionReceiver::class.java)
                .setAction(action)
                .putExtra(ServiceActionReceiver.EXTRA_MODE, mode.name)
        )
    }
}
