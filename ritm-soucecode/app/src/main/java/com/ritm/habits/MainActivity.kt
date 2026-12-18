package com.ritm.habits

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

private data class Habit(
    val id: String,
    val name: String,
    val icon: String,
    val target: String,
    val timing: String,
    val time: String,
    val days: String,
    val doneAt: String?
)

private data class HistoryEntry(val id: String, val day: String, val time: String)

class MainActivity : Activity() {
    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private val habits = mutableListOf<Habit>()
    private val history = mutableListOf<HistoryEntry>()
    private val settings = mutableMapOf<String, Any>(
        "notifications" to false,
        "quietFrom" to "22:00",
        "quietTo" to "08:00",
        "theme" to "light",
        "weekStart" to "Понедельник"
    )

    private var profileName = ""
    private var selectedTab = 0
    private var loading = false
    private var cloudReady = false
    private var syncMessage = "Подключаем облако…"
    private var remoteListener: com.google.firebase.firestore.ListenerRegistration? = null
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var syncLabel: TextView
    private val localeRu = Locale("ru", "RU")

    private val authListener = FirebaseAuth.AuthStateListener { firebaseAuth ->
        val user = firebaseAuth.currentUser
        if (user == null) {
            remoteListener?.remove()
            remoteListener = null
            loading = false
            cloudReady = false
            resetInMemoryState()
            renderSignIn()
        } else {
            profileName = profileName.ifBlank { user.displayName.orEmpty() }
            connectCloud(user.uid)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = CREAM
        window.navigationBarColor = CREAM
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        auth.addAuthStateListener(authListener)
        renderSignIn()
    }

    override fun onDestroy() {
        remoteListener?.remove()
        auth.removeAuthStateListener(authListener)
        handler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun connectCloud(uid: String) {
        if (remoteListener != null) return
        loading = true
        cloudReady = false
        syncMessage = "Загружаем из облака…"
        renderMain()
        val ref = db.collection("users").document(uid).collection("app").document("state")
        remoteListener = ref.addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
            if (error != null) {
                loading = false
                cloudReady = false
                syncMessage = "Нет связи с облаком"
                renderMain()
                toast("Не удалось загрузить данные: ${error.localizedMessage ?: "ошибка Firestore"}")
                return@addSnapshotListener
            }
            if (snapshot == null) return@addSnapshotListener
            // Wait for the server before treating a missing document as a new account.
            if (snapshot.metadata.isFromCache || snapshot.metadata.hasPendingWrites()) return@addSnapshotListener
            if (snapshot.exists()) {
                applyRemoteState(snapshot.data.orEmpty())
                loading = false
                cloudReady = true
                syncMessage = "СИНХРОНИЗИРОВАНО С ОБЛАКОМ"
                renderMain()
            } else if (loading) {
                // A new account starts with an empty cloud document, never device storage.
                profileName = auth.currentUser?.displayName.orEmpty()
                loading = false
                cloudReady = true
                saveCloud()
                renderMain()
            }
        }
        handler.postDelayed({
            if (loading && auth.currentUser?.uid == uid) {
                remoteListener?.remove()
                remoteListener = null
                loading = false
                cloudReady = false
                syncMessage = "Нет связи с облаком"
                renderMain()
            }
        }, 15000)
    }

    private fun applyRemoteState(data: Map<String, Any>) {
        habits.clear()
        (data["habits"] as? List<*>)?.forEach { item ->
            val h = item as? Map<*, *> ?: return@forEach
            habits += Habit(
                id = h["id"]?.toString().orEmpty().ifBlank { UUID.randomUUID().toString() },
                name = h["name"]?.toString().orEmpty(),
                icon = h["icon"]?.toString().orEmpty().ifBlank { "✦" },
                target = h["target"]?.toString().orEmpty(),
                timing = h["timing"]?.toString().orEmpty().ifBlank { "any" },
                time = h["time"]?.toString().orEmpty(),
                days = h["days"]?.toString().orEmpty().ifBlank { "daily" },
                doneAt = h["doneAt"]?.toString()
            )
        }
        history.clear()
        (data["history"] as? List<*>)?.forEach { item ->
            val entry = item as? Map<*, *> ?: return@forEach
            val id = entry["id"]?.toString().orEmpty()
            val day = entry["day"]?.toString().orEmpty()
            if (id.isNotBlank() && day.isNotBlank()) {
                history += HistoryEntry(id, day, entry["time"]?.toString().orEmpty())
            }
        }
        val profile = data["profile"] as? Map<*, *>
        profileName = profile?.get("name")?.toString().orEmpty()
            .ifBlank { auth.currentUser?.displayName.orEmpty() }
        val cloudSettings = data["settings"] as? Map<*, *>
        cloudSettings?.forEach { (key, value) ->
            if (key is String && key in ALLOWED_SETTINGS && value != null) settings[key] = value
        }
    }

    private fun saveCloud() {
        if (!cloudReady) return
        val user = auth.currentUser ?: return
        syncMessage = "Сохраняем в облако…"
        syncLabelOrNull()?.text = syncMessage
        val habitMaps = habits.map { h ->
            mapOf(
                "id" to h.id,
                "name" to h.name,
                "icon" to h.icon,
                "target" to h.target,
                "timing" to h.timing,
                "time" to h.time,
                "days" to h.days,
                "doneAt" to h.doneAt
            )
        }
        val historyMaps = history.takeLast(1000).map { mapOf("id" to it.id, "day" to it.day, "time" to it.time) }
        val settingsMap = mapOf(
            "notifications" to (settings["notifications"] as? Boolean ?: false),
            "quietFrom" to (settings["quietFrom"] as? String ?: "22:00"),
            "quietTo" to (settings["quietTo"] as? String ?: "08:00"),
            "theme" to (settings["theme"] as? String ?: "light"),
            "weekStart" to (settings["weekStart"] as? String ?: "Понедельник")
        )
        val payload = mapOf(
            "ownerId" to user.uid,
            "habits" to habitMaps,
            "history" to historyMaps,
            "profile" to mapOf("name" to profileName.take(40), "email" to (user.email ?: "")),
            "settings" to settingsMap,
            "updatedAt" to FieldValue.serverTimestamp()
        )
        db.collection("users").document(user.uid).collection("app").document("state")
            .set(payload)
            .addOnSuccessListener {
                syncMessage = "СИНХРОНИЗИРОВАНО С ОБЛАКОМ"
                syncLabelOrNull()?.text = syncMessage
            }
            .addOnFailureListener { error ->
                syncMessage = "Не удалось сохранить в облако"
                syncLabelOrNull()?.text = syncMessage
                toast("Ошибка сохранения: ${error.localizedMessage ?: "проверь интернет"}")
            }
    }

    private fun signInWithGoogle() {
        uiScope.launch {
            try {
                val option = GetGoogleIdOption.Builder()
                    .setServerClientId(getString(R.string.default_web_client_id))
                    .setFilterByAuthorizedAccounts(false)
                    .build()
                val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
                val result = CredentialManager.create(this@MainActivity).getCredential(this@MainActivity, request)
                val credential = result.credential
                if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                    toast("Не удалось получить Google-профиль")
                    return@launch
                }
                val googleId = GoogleIdTokenCredential.createFrom(credential.data)
                val firebaseCredential = GoogleAuthProvider.getCredential(googleId.idToken, null)
                auth.signInWithCredential(firebaseCredential)
                    .addOnFailureListener { error -> toast("Вход не выполнен: ${error.localizedMessage ?: "ошибка Google"}") }
            } catch (error: GetCredentialException) {
                toast(error.localizedMessage ?: "Вход отменён или не удалось выбрать аккаунт")
            } catch (error: Exception) {
                toast(error.localizedMessage ?: "Не получилось выполнить вход")
            }
        }
    }

    private fun signOut() {
        uiScope.launch {
            try {
                CredentialManager.create(this@MainActivity).clearCredentialState(ClearCredentialStateRequest())
            } catch (_: Exception) {
                // Firebase sign-out still works if the credential provider has no cached state.
            }
            remoteListener?.remove()
            remoteListener = null
            auth.signOut()
            resetInMemoryState()
            renderSignIn()
        }
    }

    private fun resetInMemoryState() {
        habits.clear()
        history.clear()
        profileName = ""
        cloudReady = false
        settings.clear()
        settings.putAll(mapOf(
            "notifications" to false,
            "quietFrom" to "22:00",
            "quietTo" to "08:00",
            "theme" to "light",
            "weekStart" to "Понедельник"
        ))
    }

    private fun renderSignIn() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            setBackgroundColor(CREAM)
        }
        val mark = CubeMark(this)
        root.addView(mark, LinearLayout.LayoutParams(dp(112), dp(112)).apply { gravity = Gravity.CENTER })
        root.addView(label("РИТМ", 38, INK, true).apply { gravity = Gravity.CENTER; letterSpacing = 0.08f },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(22) })
        root.addView(label("Маленькие шаги.\nТвой собственный ритм.", 20, INK, true).apply { gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        root.addView(label("Привычки хранятся в Firebase Cloud Firestore,\nа не в памяти телефона. Нужен интернет.", 14, MUTED, false).apply { gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        root.addView(actionButton("Продолжить с Google", ACCENT, Color.WHITE, ::signInWithGoogle),
            LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(30) })
        root.addView(label("Данные синхронизируются между устройствами, где ты войдёшь в аккаунт.", 12, MUTED, false).apply { gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        setContentView(root)
    }

    private fun renderMain() {
        if (auth.currentUser == null) return renderSignIn()
        val dark = isDark()
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor())
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(8))
        }
        val logo = label("РИТМ", 18, fgColor(), true).apply { letterSpacing = 0.1f }
        top.addView(logo, LinearLayout.LayoutParams(0, -2, 1f))
        syncLabel = label(if (loading) "ЗАГРУЖАЕМ" else syncMessage, 10, MUTED, true).apply { gravity = Gravity.END }
        top.addView(syncLabel)
        root.addView(top)

        val scroll = ScrollView(this).apply { isFillViewport = true; clipToPadding = false }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(24))
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bottomNav(), LinearLayout.LayoutParams(-1, dp(70)))
        setContentView(root)
        if (loading) {
            content.gravity = Gravity.CENTER
            content.addView(label("Загружаем твои привычки из облака…", 16, MUTED, false))
            return
        }
        if (!cloudReady) {
            content.addView(label("Не удалось загрузить данные из облака", 20, fgColor(), true), topMargin(20))
            content.addView(actionButton("Повторить", ACCENT, Color.WHITE, {
                remoteListener?.remove()
                remoteListener = null
                auth.currentUser?.let { connectCloud(it.uid) }
            }), topMargin(14))
            return
        }
        when (selectedTab) {
            0 -> renderHome()
            1 -> renderProgress()
            2 -> renderProfile()
            else -> renderSettings()
        }
    }

    private fun bottomNav(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(7), dp(10), dp(7))
        setBackgroundColor(cardColor())
        val titles = listOf("Сегодня", "Прогресс", "Профиль", "Настройки")
        val icons = listOf("⌂", "◷", "○", "⚙")
        titles.forEachIndexed { index, title ->
            val item = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener { selectedTab = index; renderMain() }
            }
            item.addView(label(icons[index], 19, if (selectedTab == index) ACCENT else MUTED, true).apply { gravity = Gravity.CENTER })
            item.addView(label(title, 10, if (selectedTab == index) ACCENT else MUTED, selectedTab == index).apply { gravity = Gravity.CENTER })
            addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    private fun renderHome() {
        val date = SimpleDateFormat("EEEE, d MMMM", localeRu).format(Date()).replaceFirstChar { it.titlecase(localeRu) }
        content.addView(label("ТВОЙ ТЕМП", 11, MUTED, true).apply { letterSpacing = .12f }, topMargin(10))
        content.addView(label("Сегодня", 34, fgColor(), true), topMargin(2))
        content.addView(label(date, 14, MUTED, false), topMargin(0))

        val scheduled = habits.filter(::isScheduled)
        val complete = scheduled.count { isDoneToday(it) }
        val percent = if (scheduled.isEmpty()) 0 else complete * 100 / scheduled.size
        val hero = cardColumn().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(8), dp(16))
            setBackground(rounded(if (isDark()) 0xFF292724.toInt() else 0xFF1B1A18.toInt(), 24))
        }
        val heroText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        heroText.addView(label("ПЛАН НА ДЕНЬ", 10, 0xFFC7BFB2.toInt(), true).apply { letterSpacing = .12f })
        heroText.addView(label("$complete из ${scheduled.size}", 26, Color.WHITE, true), topMargin(8))
        heroText.addView(label("${percent}% в своём ритме", 13, 0xFFD8D0C4.toInt(), false), topMargin(2))
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            this.progress = percent
            progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF51483F.toInt())
        }
        heroText.addView(progress, LinearLayout.LayoutParams(-1, dp(5)).apply { topMargin = dp(12) })
        hero.addView(heroText, LinearLayout.LayoutParams(0, -2, 1f))
        hero.addView(CubeMark(this), LinearLayout.LayoutParams(dp(84), dp(84)))
        content.addView(hero, topMargin(18))

        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(label("ТВОИ ПРИВЫЧКИ", 12, MUTED, true).apply { letterSpacing = .1f }, LinearLayout.LayoutParams(0, -2, 1f))
        titleRow.addView(label("${habits.size} всего", 12, MUTED, false))
        content.addView(titleRow, topMargin(28))

        if (scheduled.isEmpty()) {
            val empty = cardColumn()
            empty.addView(label("Сегодня можно начать с малого", 17, fgColor(), true))
            empty.addView(label("Добавь привычку — её прогресс будет синхронизироваться через Google-аккаунт.", 13, MUTED, false), topMargin(7))
            content.addView(empty, topMargin(10))
        } else {
            scheduled.forEach { habit -> content.addView(habitCard(habit), topMargin(10)) }
        }
        val otherDays = habits.filterNot(::isScheduled)
        if (otherDays.isNotEmpty()) {
            content.addView(label("НА ДРУГИЕ ДНИ", 12, MUTED, true).apply { letterSpacing = .1f }, topMargin(22))
            otherDays.forEach { habit -> content.addView(habitCard(habit), topMargin(10)) }
        }
        content.addView(actionButton("＋  Добавить привычку", ACCENT, Color.WHITE, { editHabit(null) }), topMargin(16))
        content.addView(label("Данные сохраняются в облаке. Интернет нужен для синхронизации.", 11, MUTED, false), topMargin(12))
    }

    private fun habitCard(h: Habit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(13), dp(9), dp(13))
            setBackground(rounded(cardColor(), 20, lineColor()))
        }
        row.addView(label(h.icon, 27, fgColor(), false).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(dp(44), dp(48)))
        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, dp(4), 0) }
        text.addView(label(h.name, 15, fgColor(), true))
        val whenText = if (h.timing == "remind") "В ${h.time.ifBlank { "—" }}" else "В любое время"
        val targetText = if (h.target.isBlank()) "" else " · ${h.target}"
        val doneText = if (isDoneToday(h) && h.timing == "any") " · ${h.doneAt?.takeLast(5).orEmpty()}" else ""
        text.addView(label("$whenText$targetText$doneText", 12, MUTED, false), topMargin(3))
        row.addView(text, LinearLayout.LayoutParams(0, -2, 1f))
        val done = isDoneToday(h)
        val check = label(if (done) "✓" else "○", 22, if (done) Color.WHITE else ACCENT, true).apply {
            gravity = Gravity.CENTER
            background = rounded(if (done) ACCENT else bgColor(), 18, if (done) ACCENT else lineColor())
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleHabit(h) }
        }
        row.addView(check, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(4) })
        val edit = label("⋯", 23, MUTED, true).apply {
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { editHabit(h) }
        }
        row.addView(edit, LinearLayout.LayoutParams(dp(35), dp(42)))
        return row
    }

    private fun renderProgress() {
        content.addView(label("ТВОЙ ПРОГРЕСС", 11, MUTED, true).apply { letterSpacing = .12f }, topMargin(10))
        content.addView(label("Ритм складывается", 30, fgColor(), true), topMargin(3))
        val todayCount = habits.count(::isDoneToday)
        val totalCount = habits.count(::isScheduled)
        val card = cardColumn()
        card.addView(label("$todayCount / $totalCount", 30, ACCENT, true))
        card.addView(label("привычек выполнено сегодня", 13, MUTED, false), topMargin(3))
        content.addView(card, topMargin(16))
        content.addView(label("ПОСЛЕДНИЕ 7 ДНЕЙ", 11, MUTED, true).apply { letterSpacing = .1f }, topMargin(26))
        val bars = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM; setPadding(0, dp(16), 0, 0) }
        for (offset in 6 downTo 0) {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -offset) }
            val key = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
            val count = history.count { it.day == key }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL }
            val bar = View(this).apply { background = rounded(if (count > 0) ACCENT else lineColor(), 8) }
            col.addView(bar, LinearLayout.LayoutParams(dp(25), dp((18 + count.coerceAtMost(5) * 14))))
            val day = SimpleDateFormat("EE", localeRu).format(cal.time).replaceFirstChar { it.titlecase(localeRu) }
            col.addView(label(day, 10, MUTED, false).apply { gravity = Gravity.CENTER }, topMargin(7))
            bars.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        }
        content.addView(bars)
        content.addView(label("Каждая отметка сохраняется в облачной истории.", 12, MUTED, false), topMargin(18))
    }

    private fun renderProfile() {
        val user = auth.currentUser ?: return
        content.addView(label("ТВОЙ ПРОФИЛЬ", 11, MUTED, true).apply { letterSpacing = .12f }, topMargin(10))
        content.addView(label("Профиль", 32, fgColor(), true), topMargin(3))
        val card = cardColumn()
        card.addView(label(profileName.ifBlank { "Привет!" }, 22, fgColor(), true))
        card.addView(label(user.email.orEmpty(), 14, MUTED, false), topMargin(5))
        card.addView(label("Вход через Google · хранение в Firebase Cloud Firestore", 12, MUTED, false), topMargin(13))
        content.addView(card, topMargin(14))
        content.addView(actionButton("Изменить имя", fgColor(), bgColor(), ::editProfileName), topMargin(12))
        content.addView(actionButton("Выйти из Google", lineColor(), fgColor(), ::signOut), topMargin(10))
        content.addView(actionButton("Удалить облачные данные", 0xFFF5DFD8.toInt(), 0xFF8C3527.toInt(), ::confirmClearCloud), topMargin(10))
        content.addView(label("Электронная почта берётся из Google-профиля. Привычки не сохраняются в локальной базе телефона.", 12, MUTED, false), topMargin(14))
    }

    private fun renderSettings() {
        content.addView(label("ПОД ТЕБЯ", 11, MUTED, true).apply { letterSpacing = .12f }, topMargin(10))
        content.addView(label("Настройки", 32, fgColor(), true), topMargin(3))
        val appearance = cardColumn()
        appearance.addView(label("Вид приложения", 16, fgColor(), true))
        appearance.addView(choiceButton("Тема: ${if (isDark()) "тёмная" else "светлая"}") {
            settings["theme"] = if (isDark()) "light" else "dark"
            saveCloud(); renderMain()
        }, topMargin(11))
        appearance.addView(choiceButton("Неделя с: ${settings["weekStart"]}") {
            settings["weekStart"] = if (settings["weekStart"] == "Понедельник") "Воскресенье" else "Понедельник"
            saveCloud(); renderMain()
        }, topMargin(8))
        content.addView(appearance, topMargin(14))

        val quiet = cardColumn()
        quiet.addView(label("Тихие часы", 16, fgColor(), true))
        quiet.addView(label("Настройка сохраняется в облаке и задаёт предпочтительное время без напоминаний.", 12, MUTED, false), topMargin(5))
        quiet.addView(choiceButton("С ${settings["quietFrom"]}") { chooseTime("quietFrom") }, topMargin(10))
        quiet.addView(choiceButton("До ${settings["quietTo"]}") { chooseTime("quietTo") }, topMargin(7))
        content.addView(quiet, topMargin(12))

        val info = cardColumn()
        info.addView(label("Приватность", 16, fgColor(), true))
        info.addView(label("Имя, email, привычки, отметки и настройки хранятся в Firebase Cloud Firestore в регионе Mumbai. На телефоне данные привычек не сохраняются; без интернета приложение не сможет их загрузить или записать.", 12, MUTED, false), topMargin(7))
        info.addView(actionButton("Политика конфиденциальности", lineColor(), fgColor(), ::showPrivacy), topMargin(11))
        content.addView(info, topMargin(12))
        content.addView(label("РИТМ · ANDROID 1.0", 10, MUTED, true).apply { gravity = Gravity.CENTER }, topMargin(20))
    }

    private fun editHabit(existing: Habit?) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(2)) }
        val name = EditText(this).apply { hint = "Название привычки"; setSingleLine(); setText(existing?.name.orEmpty()) }
        val icon = EditText(this).apply { hint = "Эмодзи, например 📚"; setSingleLine(); setText(existing?.icon ?: "✦") }
        val target = EditText(this).apply { hint = "Цель или заметка"; setSingleLine(); setText(existing?.target.orEmpty()) }
        val timing = Spinner(this).apply {
            adapter = spinnerAdapter(listOf("В любое время", "В выбранный час"))
            setSelection(if (existing?.timing == "remind") 1 else 0)
        }
        val timeButton = choiceButton("Время: ${existing?.time?.ifBlank { "09:00" } ?: "09:00"}") { }
        fun updateTimeText(value: String) { timeButton.text = "Время: $value" }
        timeButton.setOnClickListener {
            val parts = timeButton.text.toString().substringAfter(": ").split(":")
            val hour = parts.getOrNull(0)?.toIntOrNull() ?: 9
            val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0
            TimePickerDialog(this, { _, h, m -> updateTimeText(String.format(Locale.US, "%02d:%02d", h, m)) }, hour, minute, true).show()
        }
        timeButton.visibility = if (timing.selectedItemPosition == 1) View.VISIBLE else View.GONE
        timing.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                timeButton.visibility = if (position == 1) View.VISIBLE else View.GONE
            }
        }
        val daysValues = listOf("Каждый день", "По будням", "По выходным")
        val days = Spinner(this).apply {
            adapter = spinnerAdapter(daysValues)
            setSelection(when (existing?.days) { "weekdays" -> 1; "weekends" -> 2; else -> 0 })
        }
        form.addView(fieldLabel("Название")); form.addView(name)
        form.addView(fieldLabel("Значок")); form.addView(icon)
        form.addView(fieldLabel("Цель / заметка")); form.addView(target)
        form.addView(fieldLabel("Когда выполнять")); form.addView(timing)
        form.addView(timeButton, topMargin(4))
        form.addView(fieldLabel("Дни")); form.addView(days)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Новая привычка" else "Редактировать привычку")
            .setView(form)
            .setPositiveButton("Сохранить", null)
            .setNegativeButton(if (existing == null) "Отмена" else "Удалить", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = name.text.toString().trim()
                if (value.isBlank()) { name.error = "Введи название"; return@setOnClickListener }
                if (existing == null && habits.size >= 100) {
                    name.error = "Можно добавить до 100 привычек"
                    return@setOnClickListener
                }
                val id = existing?.id ?: UUID.randomUUID().toString()
                val newHabit = Habit(
                    id = id,
                    name = value.take(40),
                    icon = icon.text.toString().trim().ifBlank { "✦" }.take(8),
                    target = target.text.toString().trim().take(50),
                    timing = if (timing.selectedItemPosition == 1) "remind" else "any",
                    time = timeButton.text.toString().substringAfter(": "),
                    days = when (days.selectedItemPosition) { 1 -> "weekdays"; 2 -> "weekends"; else -> "daily" },
                    doneAt = existing?.doneAt
                )
                val oldIndex = habits.indexOfFirst { it.id == id }
                if (oldIndex >= 0) habits[oldIndex] = newHabit else habits.add(newHabit)
                dialog.dismiss()
                renderMain(); saveCloud()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (existing != null) {
                    AlertDialog.Builder(this)
                        .setMessage("Удалить привычку? Её отметки тоже удалятся из истории.")
                        .setNegativeButton("Отмена", null)
                        .setPositiveButton("Удалить") { _, _ ->
                            habits.removeAll { it.id == existing.id }
                            history.removeAll { it.id == existing.id }
                            dialog.dismiss(); renderMain(); saveCloud()
                        }.show()
                } else dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun toggleHabit(habit: Habit) {
        val day = todayKey()
        if (isDoneToday(habit)) {
            val index = habits.indexOfFirst { it.id == habit.id }
            if (index >= 0) habits[index] = habit.copy(doneAt = null)
            history.removeAll { it.id == habit.id && it.day == day }
        } else {
            val time = SimpleDateFormat("HH:mm", Locale.US).format(Date())
            val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).format(Date())
            val index = habits.indexOfFirst { it.id == habit.id }
            if (index >= 0) habits[index] = habit.copy(doneAt = stamp)
            history.removeAll { it.id == habit.id && it.day == day }
            history += HistoryEntry(habit.id, day, time)
        }
        renderMain(); saveCloud()
    }

    private fun editProfileName() {
        val input = EditText(this).apply { hint = "Имя"; setSingleLine(); setText(profileName) }
        AlertDialog.Builder(this).setTitle("Имя профиля").setView(input)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить") { _, _ ->
                profileName = input.text.toString().trim().take(40)
                saveCloud(); renderMain()
            }.show()
    }

    private fun chooseTime(key: String) {
        val value = settings[key] as? String ?: "22:00"
        val parts = value.split(":")
        TimePickerDialog(this, { _, hour, minute ->
            settings[key] = String.format(Locale.US, "%02d:%02d", hour, minute)
            saveCloud(); renderMain()
        }, parts.getOrNull(0)?.toIntOrNull() ?: 22, parts.getOrNull(1)?.toIntOrNull() ?: 0, true).show()
    }

    private fun confirmClearCloud() {
        AlertDialog.Builder(this)
            .setTitle("Удалить данные из облака?")
            .setMessage("Будут удалены привычки, история и настройки из Firestore. Отменить это нельзя.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                val user = auth.currentUser ?: return@setPositiveButton
                remoteListener?.remove(); remoteListener = null
                db.collection("users").document(user.uid).collection("app").document("state")
                    .delete()
                    .addOnSuccessListener { signOut() }
                    .addOnFailureListener { toast("Не удалось удалить данные: ${it.localizedMessage}") }
            }.show()
    }

    private fun showPrivacy() {
        AlertDialog.Builder(this)
            .setTitle("Политика конфиденциальности")
            .setMessage("Вход выполняется через Google и Firebase Authentication. Имя, email, привычки, история отметок и настройки хранятся в Firebase Cloud Firestore проекта ritm-2791b в регионе Mumbai. В приложении отключено постоянное локальное хранение Firestore; для просмотра и записи нужен интернет. Доступ к документу разрешён только аккаунту-владельцу. Данные можно удалить в профиле.")
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun isDoneToday(habit: Habit) = habit.doneAt?.startsWith(todayKey()) == true

    private fun isScheduled(habit: Habit): Boolean {
        val day = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        return when (habit.days) {
            "weekdays" -> day in Calendar.MONDAY..Calendar.FRIDAY
            "weekends" -> day == Calendar.SATURDAY || day == Calendar.SUNDAY
            else -> true
        }
    }

    private fun todayKey() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    private fun isDark() = settings["theme"] == "dark"
    private fun bgColor() = if (isDark()) 0xFF171614.toInt() else CREAM
    private fun cardColor() = if (isDark()) 0xFF24221F.toInt() else 0xFFFFFEFA.toInt()
    private fun fgColor() = if (isDark()) 0xFFF7F1E7.toInt() else INK
    private fun lineColor() = if (isDark()) 0xFF46413A.toInt() else 0xFFE2DDD2.toInt()
    private fun syncLabelOrNull(): TextView? = if (::syncLabel.isInitialized) syncLabel else null
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Int, color: Int, bold: Boolean): TextView = TextView(this).apply {
        this.text = text
        textSize = size.toFloat()
        setTextColor(color)
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        includeFontPadding = true
    }

    private fun topMargin(value: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(value) }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun cardColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(15), dp(16), dp(15))
        setBackground(rounded(cardColor(), 20, lineColor()))
    }

    private fun actionButton(text: String, background: Int, foreground: Int, action: () -> Unit): TextView = label(text, 15, foreground, true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setBackground(rounded(background, 17))
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun choiceButton(text: String, action: () -> Unit): TextView = label(text, 14, fgColor(), false).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(13), dp(11), dp(13), dp(11))
        setBackground(rounded(bgColor(), 13, lineColor()))
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun fieldLabel(text: String) = label(text, 12, MUTED, true).apply { setPadding(dp(3), dp(8), 0, 0) }

    private fun spinnerAdapter(items: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_item, items).also {
        it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
    }

    companion object {
        private const val CREAM = 0xFFF5F2EA.toInt()
        private const val INK = 0xFF1B1A18.toInt()
        private const val MUTED = 0xFF777269.toInt()
        private const val ACCENT = 0xFFD94F32.toInt()
        private val ALLOWED_SETTINGS = setOf("notifications", "quietFrom", "quietTo", "theme", "weekStart")
    }
}

private class CubeMark(context: android.content.Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val side = minOf(width, height).toFloat() * .72f
        val cx = width / 2f; val cy = height / 2f
        val top = Path().apply { moveTo(cx, cy - side * .48f); lineTo(cx + side * .48f, cy - side * .22f); lineTo(cx, cy + side * .04f); lineTo(cx - side * .48f, cy - side * .22f); close() }
        paint.color = 0xFFF17B46.toInt(); canvas.drawPath(top, paint)
        val left = Path().apply { moveTo(cx - side * .48f, cy - side * .22f); lineTo(cx, cy + side * .04f); lineTo(cx, cy + side * .55f); lineTo(cx - side * .48f, cy + side * .29f); close() }
        paint.color = 0xFFA83220.toInt(); canvas.drawPath(left, paint)
        val right = Path().apply { moveTo(cx + side * .48f, cy - side * .22f); lineTo(cx, cy + side * .04f); lineTo(cx, cy + side * .55f); lineTo(cx + side * .48f, cy + side * .29f); close() }
        paint.color = 0xFFD94F32.toInt(); canvas.drawPath(right, paint)
    }
}
