package com.AppTamer.optimizer

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/* Stubborn apps: wake-up cause + extra commands that can each be reset. */

data class AdvRec(
    val wakes: Int = 0,
    val cause: String = "",
    val cmds: Map<String, String> = emptyMap()   // command id -> value before we changed it
)

// order: EN, TH, HI, ID, AR, VI, BN (same as enum Lang)
private fun tx(l: Lang, vararg v: String) = v[l.ordinal]

private class AdvCmd(val id: String, val title: (Lang) -> String, val desc: (Lang) -> String, val minSdk: Int = 29)

private val COMMANDS = listOf(
    AdvCmd("wake",
        { tx(it, "Block wake locks", "ห้ามปลุก CPU", "वेक लॉक रोकें", "Blokir wake lock", "حظر إبقاء المعالج مستيقظًا", "Chặn đánh thức CPU", "ওয়েক লক বন্ধ") },
        { tx(it, "The app can no longer keep the CPU awake. Screen-off work may stop.", "แอปจะกันเครื่องไม่ให้หลับได้ยากขึ้น งานตอนปิดจออาจหยุด", "ऐप अब CPU को जगाए नहीं रख सकेगा। स्क्रीन बंद होने पर काम रुक सकता है।", "Aplikasi tidak bisa lagi menahan CPU tetap aktif. Pekerjaan saat layar mati bisa berhenti.", "لن يستطيع التطبيق إبقاء المعالج مستيقظًا. قد يتوقف العمل عند إطفاء الشاشة.", "Ứng dụng không thể giữ CPU thức nữa. Tác vụ khi tắt màn hình có thể dừng.", "অ্যাপ আর CPU জাগিয়ে রাখতে পারবে না। স্ক্রিন বন্ধ অবস্থার কাজ থেমে যেতে পারে।") }),
    AdvCmd("fgs",
        { tx(it, "Block foreground services", "ห้ามบริการเบื้องหน้า", "फ़ोरग्राउंड सेवाएँ रोकें", "Blokir layanan latar depan", "حظر خدمات الواجهة الأمامية", "Chặn dịch vụ tiền cảnh", "ফোরগ্রাউন্ড সার্ভিস বন্ধ") },
        { tx(it, "Some apps may crash. Music playback or calls may stop working.", "บางแอปอาจเด้ง และการเล่นเพลงหรือโทรอาจใช้ไม่ได้", "कुछ ऐप क्रैश हो सकते हैं। संगीत या कॉल बंद हो सकते हैं।", "Beberapa aplikasi bisa crash. Musik atau panggilan bisa tidak berfungsi.", "قد تتعطل بعض التطبيقات. وقد يتوقف تشغيل الموسيقى أو المكالمات.", "Một số ứng dụng có thể bị văng. Phát nhạc hoặc gọi điện có thể không hoạt động.", "কিছু অ্যাপ ক্র্যাশ করতে পারে। গান বাজানো বা কল কাজ নাও করতে পারে।") }),
    AdvCmd("bucket",
        { tx(it, "Restricted bucket", "จำกัดระดับสูงสุด", "अधिकतम प्रतिबंध", "Batasi maksimal", "التقييد الأقصى", "Hạn chế tối đa", "সর্বোচ্চ সীমাবদ্ধতা") },
        { tx(it, "Much less background time. Notifications may be late.", "ระบบจะให้แอปทำงานเบื้องหลังน้อยลงมาก การแจ้งเตือนอาจช้า", "बैकग्राउंड समय बहुत कम होगा। नोटिफ़िकेशन देर से आ सकते हैं।", "Waktu latar belakang jauh berkurang. Notifikasi bisa terlambat.", "وقت أقل بكثير في الخلفية. قد تتأخر الإشعارات.", "Thời gian chạy nền giảm nhiều. Thông báo có thể đến trễ.", "ব্যাকগ্রাউন্ড সময় অনেক কমবে। নোটিফিকেশন দেরিতে আসতে পারে।") }, 30),
    AdvCmd("alarm",
        { tx(it, "Block exact alarms", "ห้ามปลุกตรงเวลา", "सटीक अलार्म रोकें", "Blokir alarm tepat waktu", "حظر المنبهات الدقيقة", "Chặn báo thức chính xác", "নির্ভুল অ্যালার্ম বন্ধ") },
        { tx(it, "No exact alarms. The app may be closed once.", "แอปตั้งปลุกตรงเวลาไม่ได้ และอาจถูกปิดหนึ่งครั้ง", "सटीक अलार्म नहीं लगेंगे। ऐप एक बार बंद हो सकता है।", "Tidak bisa memasang alarm tepat waktu. Aplikasi mungkin ditutup sekali.", "لا منبهات دقيقة. قد يُغلق التطبيق مرة واحدة.", "Không đặt được báo thức chính xác. Ứng dụng có thể bị đóng một lần.", "নির্ভুল অ্যালার্ম দেওয়া যাবে না। অ্যাপ একবার বন্ধ হতে পারে।") }, 31),
    AdvCmd("idle",
        { tx(it, "Remove battery exemption + force stop", "ถอนยกเว้นแบต + บังคับหยุด", "बैटरी छूट हटाएँ + फ़ोर्स स्टॉप", "Cabut pengecualian baterai + paksa berhenti", "إزالة استثناء البطارية + إيقاف إجباري", "Bỏ miễn trừ pin + buộc dừng", "ব্যাটারি ছাড় সরান + ফোর্স স্টপ") },
        { tx(it, "Lets the system doze this app, then force stops it.", "ให้ระบบหลับแอปนี้ได้ตามปกติ แล้วบังคับหยุดทันที", "सिस्टम इस ऐप को सुला सकेगा, फिर इसे फ़ोर्स स्टॉप करता है।", "Sistem boleh menidurkan aplikasi ini, lalu dipaksa berhenti.", "يسمح للنظام بإسكان التطبيق ثم يوقفه إجباريًا.", "Cho phép hệ thống ngủ đông ứng dụng rồi buộc dừng.", "সিস্টেমকে অ্যাপটি ঘুম পাড়াতে দেয়, তারপর ফোর্স স্টপ করে।") })
)

object Advanced {
    private val sp get() = Engine.app.getSharedPreferences("apptamer_adv", Context.MODE_PRIVATE)
    val state by lazy { MutableStateFlow(load()) }

    private fun load(): Map<String, AdvRec> = runCatching {
        val root = JSONObject(sp.getString("data", "{}") ?: "{}")
        root.keys().asSequence().associateWith { pkg ->
            val o = root.getJSONObject(pkg)
            val c = o.optJSONObject("cmds") ?: JSONObject()
            AdvRec(o.optInt("wakes"), o.optString("cause"), c.keys().asSequence().associateWith { c.getString(it) })
        }
    }.getOrDefault(emptyMap())

    @Synchronized
    private fun update(pkg: String, f: (AdvRec) -> AdvRec) {
        val map = state.value.toMutableMap()
        val rec = f(map[pkg] ?: AdvRec())
        if (rec.wakes == 0 && rec.cmds.isEmpty()) map.remove(pkg) else map[pkg] = rec
        state.value = map
        val root = JSONObject()
        map.forEach { (p, r) ->
            val c = JSONObject()
            r.cmds.forEach { (k, v) -> c.put(k, v) }
            root.put(p, JSONObject().put("wakes", r.wakes).put("cause", r.cause).put("cmds", c))
        }
        sp.edit().putString("data", root.toString()).apply()
    }

    fun onWake(pkg: String) {
        if (!Sh.ok(pkg)) return
        Engine.scope.launch {
            val line = Sh.run("logcat -b events -d -v time | grep am_proc_start | grep -F $pkg | tail -n 1").out
            val m = Regex("""am_proc_start[^\[]*\[\d+,\d+,\d+,([^,]+),([^,]*),\{?([^\]}]*)""").find(line)
            val cause = if (m != null && m.groupValues[1].substringBefore(':') == pkg) {
                line.take(14) + "  " + m.groupValues[2] + "  " + m.groupValues[3].substringAfter('/')
            } else ""
            update(pkg) { it.copy(wakes = it.wakes + 1, cause = cause) }
        }
    }

    private suspend fun appop(pkg: String, op: String): String {
        val out = Sh.run("cmd appops get $pkg $op").out
        return Regex("$op: (\\w+)").find(out)?.groupValues?.get(1) ?: "default"
    }

    suspend fun apply(pkg: String, id: String): Boolean {
        if (!Sh.ok(pkg) || Engine.isProtected(pkg)) return false
        val before: String
        val command: String
        when (id) {
            "wake" -> { before = appop(pkg, "WAKE_LOCK"); command = "cmd appops set $pkg WAKE_LOCK ignore" }
            "fgs" -> { before = appop(pkg, "START_FOREGROUND"); command = "cmd appops set $pkg START_FOREGROUND ignore" }
            "bucket" -> {
                before = Sh.run("am get-standby-bucket $pkg").out.trim()
                command = "am set-standby-bucket $pkg restricted"
            }
            "alarm" -> { before = appop(pkg, "SCHEDULE_EXACT_ALARM"); command = "cmd appops set $pkg SCHEDULE_EXACT_ALARM deny" }
            "idle" -> {
                val listed = Sh.run("dumpsys deviceidle whitelist").out.lineSequence().any { it.startsWith("user,$pkg,") }
                before = if (listed) "user" else "none"
                command = (if (listed) "dumpsys deviceidle whitelist -$pkg; " else "") + "am force-stop $pkg"
            }
            else -> return false
        }
        val ok = Sh.run(command).code == 0
        // keep the very first "before" value so reset goes back to the original
        if (ok) update(pkg) { it.copy(cmds = if (id in it.cmds) it.cmds else it.cmds + (id to before)) }
        return ok
    }

    suspend fun reset(pkg: String, id: String): Boolean {
        val before = state.value[pkg]?.cmds?.get(id) ?: return true
        val mode = if (before in listOf("allow", "ignore", "deny", "default", "foreground")) before else "default"
        val command = when (id) {
            "wake" -> "cmd appops set $pkg WAKE_LOCK $mode"
            "fgs" -> "cmd appops set $pkg START_FOREGROUND $mode"
            "bucket" -> {
                val b = before.toIntOrNull() ?: 10
                "am set-standby-bucket $pkg " + if (b < 10) "active" else b.toString()
            }
            "alarm" -> "cmd appops set $pkg SCHEDULE_EXACT_ALARM $mode"
            "idle" -> if (before == "user") "dumpsys deviceidle whitelist +$pkg" else "true"
            else -> "true"
        }
        val ok = Sh.run(command).code == 0
        if (ok) update(pkg) { it.copy(cmds = it.cmds - id) }
        return ok
    }

    suspend fun resetApp(pkg: String) {
        state.value[pkg]?.cmds?.keys?.toList()?.forEach { reset(pkg, it) }
    }

    suspend fun resetAll() {
        state.value.keys.toList().forEach { resetApp(it) }
    }

    fun forget(pkg: String) = update(pkg) { it.copy(wakes = 0, cause = "") }
}

@Composable
fun AdvancedSection() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val l = LocalLang.current
    val data by Advanced.state.collectAsState()
    val apps by Engine.apps.collectAsState()
    var confirm by remember { mutableStateOf<Pair<String, AdvCmd>?>(null) }
    val pkgs = (data.filter { it.value.cmds.isNotEmpty() || it.value.wakes > 2 }.keys +
        apps.filter { it.unmanageable }.map { it.pkg }).distinct()
    if (pkgs.isEmpty()) return

    fun act(action: suspend () -> Boolean) {
        if (!requireShz(ctx)) return
        Engine.scope.launch {
            val ok = action()
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                toast(ctx, if (ok) tx(l, "Done", "สำเร็จ", "हो गया", "Berhasil", "تم", "Xong", "সম্পন্ন") else tx(l, "Command failed", "คำสั่งไม่สำเร็จ", "कमांड विफल", "Perintah gagal", "فشل الأمر", "Lệnh thất bại", "কমান্ড ব্যর্থ"))
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tx(l, "Stubborn apps", "แอปที่จัดการยาก", "ज़िद्दी ऐप्स", "Aplikasi bandel", "تطبيقات عنيدة", "Ứng dụng khó quản lý", "একগুঁয়ে অ্যাপ"), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
        pkgs.forEach { pkg ->
            val rec = data[pkg] ?: AdvRec()
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(pkg, 32.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(Engine.labelOf(pkg), fontWeight = FontWeight.SemiBold)
                    }
                    Text(tx(l, "Woke up %s times", "ฟื้นขึ้นมา %s ครั้ง", "%s बार जागा", "Bangun %s kali", "استيقظ %s مرات", "Đã thức dậy %s lần", "%s বার জেগেছে").replace("%s", rec.wakes.toString()), fontSize = 12.sp)
                    Text(
                        tx(l, "Last cause: ", "สาเหตุล่าสุด: ", "पिछला कारण: ", "Penyebab terakhir: ", "آخر سبب: ", "Nguyên nhân gần nhất: ", "শেষ কারণ: ") + rec.cause.ifEmpty { tx(l, "unknown", "ระบุไม่ได้", "अज्ञात", "tidak diketahui", "غير معروف", "không rõ", "অজানা") },
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    COMMANDS.filter { Build.VERSION.SDK_INT >= it.minSdk }.forEach { c ->
                        val used = c.id in rec.cmds
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text((if (used) "✓ " else "") + c.title(l), Modifier.weight(1f), fontSize = 13.sp)
                            TextButton({ if (used) act { Advanced.reset(pkg, c.id) } else confirm = pkg to c }) {
                                Text(if (used) tx(l, "Reset", "รีเซ็ต", "रीसेट", "Reset", "إعادة ضبط", "Đặt lại", "রিসেট") else tr(l, "apply"))
                            }
                        }
                    }
                    if (rec.cmds.isNotEmpty()) OutlinedButton({ act { Advanced.resetApp(pkg); true } }, Modifier.fillMaxWidth()) {
                        Text(tx(l, "Reset all for this app", "รีเซ็ตทั้งหมดของแอปนี้", "इस ऐप का सब रीसेट करें", "Reset semua untuk aplikasi ini", "إعادة ضبط كل شيء لهذا التطبيق", "Đặt lại tất cả cho ứng dụng này", "এই অ্যাপের সব রিসেট"))
                    } else if (rec.wakes > 0) TextButton({ Advanced.forget(pkg) }) { Text(tx(l, "Dismiss", "ลบรายการนี้", "सूची से हटाएँ", "Hapus dari daftar", "إزالة من القائمة", "Bỏ mục này", "তালিকা থেকে সরান")) }
                }
            }
        }
    }

    confirm?.let { (pkg, c) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(c.title(l)) },
            text = { Text(Engine.labelOf(pkg) + "\n\n" + c.desc(l)) },
            confirmButton = { TextButton({ confirm = null; act { Advanced.apply(pkg, c.id) } }) { Text(tr(l, "confirm")) } },
            dismissButton = { TextButton({ confirm = null }) { Text(tr(l, "cancel")) } }
        )
    }
}
