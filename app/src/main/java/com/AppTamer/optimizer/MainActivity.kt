@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@file:Suppress("DEPRECATION", "MissingPermission")

package com.AppTamer.optimizer

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.LruCache
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

/*
 * AppTamer - com.AppTamer.optimizer
 * Single-file implementation: models, i18n, storage, Shizuku shell, engine,
 * foreground service, boot receiver, Compose UI.
 * Requires Shizuku running + permission granted to this app.
 */

// ============================================================ Models

enum class Lang(val code: String, val native: String) {
    EN("en", "English"), TH("th", "ไทย"), HI("hi", "हिन्दी"), ID("id", "Bahasa Indonesia"),
    AR("ar", "العربية"), VI("vi", "Tiếng Việt"), BN("bn", "বাংলা")
}

enum class Mode(val key: String) { GENTLE("gentle"), BALANCED("balanced"), EXTREME("extreme") }
enum class AppState { RUNNING, SLEEPING, SYNCING, UNMANAGEABLE }
enum class ShzState { OFF, NO_PERM, READY }

const val MAX_ESCAPES = 2
const val REL_MAX_ROUNDS = 10   // unlimited-rounds mode: total wake-ups before it reports and switches off
const val REL_FORCE_AT = 4      // unlimited-rounds mode: Nth wake-up of one app = immediate force stop
val KILL_OPTS = listOf(1, 5, 10, 15, 30, 60, 120, 180, 360)
val TIMER_STEPS = listOf(1, 2, 5, 10, 15, 30, 45, 60, 90, 120, 180, 240, 360, 480, 720, 1440)
val SYNC_OPTS = listOf(1, 5, 15, 30, 60, 180, 360, 720, 1440)
val RAM_OPTS = listOf(0, 400, 512, 640, 768, 896, 1024)

fun fmtMin(m: Int) = when {
    m < 60 -> "${m}m"
    m % 60 == 0 -> "${m / 60}h"
    else -> "${m / 60}h${m % 60}m"
}

data class ManagedApp(
    val pkg: String,
    val label: String,
    val isSystem: Boolean = false,
    val mode: Mode = Mode.BALANCED,
    val timerMin: Int = 15,
    val ramLimitMb: Int = 0,
    val syncUntil: Long = 0L,
    val escapes: Int = 0,
    val unmanageable: Boolean = false,
    // runtime only (not persisted)
    val bgSince: Long = 0L,
    val tamedAt: Long = 0L,
    val tamed: Boolean = false,
    val appliedMode: Mode? = null,
    val ramMb: Int = 0,
    val alive: Boolean = false,
    val peakRam: Int = 0,
    val wakes: Int = 0
) {
    fun state(now: Long) = when {
        unmanageable -> AppState.UNMANAGEABLE
        syncUntil > now -> AppState.SYNCING
        tamed -> AppState.SLEEPING
        else -> AppState.RUNNING
    }

    fun toJson(): JSONObject = JSONObject().put("pkg", pkg).put("label", label).put("sys", isSystem)
        .put("mode", mode.name).put("timer", timerMin).put("ram", ramLimitMb)
        .put("syncUntil", syncUntil).put("esc", escapes).put("bad", unmanageable)

    companion object {
        fun fromJson(o: JSONObject) = ManagedApp(
            pkg = o.getString("pkg"),
            label = o.optString("label", o.getString("pkg")),
            isSystem = o.optBoolean("sys"),
            mode = runCatching { Mode.valueOf(o.optString("mode", "BALANCED")) }.getOrDefault(Mode.BALANCED),
            timerMin = o.optInt("timer", 15),
            ramLimitMb = o.optInt("ram", 0),
            syncUntil = o.optLong("syncUntil"),
            escapes = o.optInt("esc"),
            unmanageable = o.optBoolean("bad")
        )
    }
}

data class Profile(val name: String, val apps: List<ManagedApp>) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("apps", JSONArray(apps.map { it.toJson() }))
    companion object {
        fun fromJson(o: JSONObject) = Profile(o.getString("name"), o.getJSONArray("apps").objs().map { ManagedApp.fromJson(it) })
    }
}

data class LogEntry(
    val time: Long, val pkg: String, val label: String, val kind: String, val ok: Boolean,
    val a: String = "", val b: String = "", val c: String = "", val ram: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().put("t", time).put("pkg", pkg).put("label", label).put("kind", kind)
        .put("ok", ok).put("a", a).put("b", b).put("c", c).put("ram", ram)

    companion object {
        fun fromJson(o: JSONObject) = LogEntry(
            o.getLong("t"), o.optString("pkg"), o.optString("label"), o.optString("kind"), o.optBoolean("ok", true),
            o.optString("a"), o.optString("b"), o.optString("c"), o.optInt("ram")
        )
    }
}

data class Prefs(
    val lang: Lang = Lang.EN,
    val accepted: Boolean = false,
    val monitoring: Boolean = true,
    val protectActive: Boolean = true,
    val ramIntervalSec: Int = 60,
    val schedOn: Boolean = false, val schedStart: Int = 22, val schedEnd: Int = 6,
    val battOn: Boolean = false, val battPct: Int = 20,
    val userProtected: Set<String> = emptySet(),
    val newAppAlert: Boolean = true,
    val watchdog: Boolean = false,
    val selfStopOn: Boolean = false, val selfStopMin: Int = 30,
    val autoStopped: Boolean = false, val resumeWatchdog: Boolean = false,
    val killAllOn: Boolean = false, val killAllMin: Int = 30,
    val relentless: Boolean = false,
    val theme: Int = 0            // 0 = follow system, 1 = light, 2 = dark
) {
    fun toJson(): JSONObject = JSONObject().put("lang", lang.code).put("accepted", accepted)
        .put("monitoring", monitoring).put("protectActive", protectActive).put("ramInt", ramIntervalSec)
        .put("schedOn", schedOn).put("schedStart", schedStart).put("schedEnd", schedEnd)
        .put("battOn", battOn).put("battPct", battPct).put("prot", JSONArray(userProtected.toList()))
        .put("newAlert", newAppAlert).put("watchdog", watchdog)
        .put("selfOn", selfStopOn).put("selfMin", selfStopMin).put("autoStopped", autoStopped).put("resumeWd", resumeWatchdog)
        .put("killOn", killAllOn).put("killMin", killAllMin).put("rel", relentless).put("theme", theme)
}

fun prefsFrom(o: JSONObject): Prefs {
    val arr = o.optJSONArray("prot")
    return Prefs(
        lang = Lang.values().firstOrNull { it.code == o.optString("lang", "en") } ?: Lang.EN,
        accepted = o.optBoolean("accepted"),
        monitoring = o.optBoolean("monitoring", true),
        protectActive = o.optBoolean("protectActive", true),
        ramIntervalSec = o.optInt("ramInt", 60),
        schedOn = o.optBoolean("schedOn"), schedStart = o.optInt("schedStart", 22), schedEnd = o.optInt("schedEnd", 6),
        battOn = o.optBoolean("battOn"), battPct = o.optInt("battPct", 20),
        newAppAlert = o.optBoolean("newAlert", true), watchdog = o.optBoolean("watchdog"),
        selfStopOn = o.optBoolean("selfOn"), selfStopMin = o.optInt("selfMin", 30).coerceIn(1, 50),
        autoStopped = o.optBoolean("autoStopped"), resumeWatchdog = o.optBoolean("resumeWd"),
        killAllOn = o.optBoolean("killOn"), killAllMin = o.optInt("killMin", 30).coerceIn(1, 360),
        relentless = o.optBoolean("rel"),
        theme = o.optInt("theme", 0).coerceIn(0, 2),
        userProtected = if (arr == null) emptySet() else (0 until arr.length()).map { arr.getString(it) }.toSet()
    )
}

fun JSONArray.objs(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

// ============================================================ i18n  (order: EN, TH, HI, ID, AR, VI, BN)

private fun s(vararg v: String) = v.toList()

private val STR_A: Map<String, List<String>> = mapOf(
    "apps" to s("Apps", "แอป", "ऐप्स", "Aplikasi", "التطبيقات", "Ứng dụng", "অ্যাপস"),
    "logs" to s("Logs", "บันทึก", "लॉग", "Log", "السجلات", "Nhật ký", "লগ"),
    "settings" to s("Settings", "ตั้งค่า", "सेटिंग्स", "Pengaturan", "الإعدادات", "Cài đặt", "সেটিংস"),
    "shz_ok" to s("Shizuku Connected", "Shizuku เชื่อมต่อแล้ว", "Shizuku कनेक्टेड", "Shizuku Terhubung", "Shizuku متصل", "Shizuku đã kết nối", "Shizuku সংযুক্ত"),
    "shz_off" to s("Shizuku Not Running", "Shizuku ไม่ทำงาน", "Shizuku चालू नहीं", "Shizuku Tidak Berjalan", "Shizuku لا يعمل", "Shizuku chưa chạy", "Shizuku চালু নেই"),
    "shz_perm" to s("Permission Needed", "ต้องการสิทธิ์", "अनुमति आवश्यक", "Perlu Izin", "مطلوب إذن", "Cần cấp quyền", "অনুমতি দরকার"),
    "grant" to s("Grant", "ให้สิทธิ์", "अनुमति दें", "Beri Izin", "منح", "Cấp quyền", "অনুমতি দিন"),
    "open_shz" to s("Open Shizuku", "เปิด Shizuku", "Shizuku खोलें", "Buka Shizuku", "افتح Shizuku", "Mở Shizuku", "Shizuku খুলুন"),
    "sync_all" to s("Sync All Temporarily", "ซิงค์ทั้งหมดชั่วคราว", "सभी को अस्थायी सिंक", "Sinkron Semua Sementara", "مزامنة الكل مؤقتًا", "Đồng bộ tất cả tạm thời", "সব সাময়িক সিঙ্ক"),
    "managed" to s("Managed Apps (%s)", "แอปที่จัดการ (%s)", "प्रबंधित ऐप्स (%s)", "Aplikasi Dikelola (%s)", "التطبيقات المُدارة (%s)", "Ứng dụng quản lý (%s)", "পরিচালিত অ্যাপ (%s)"),
    "filter" to s("Filter", "ตัวกรอง", "फ़िल्टर", "Filter", "تصفية", "Lọc", "ফিল্টার"),
    "f_all" to s("All", "ทั้งหมด", "सभी", "Semua", "الكل", "Tất cả", "সব"),
    "f_inst" to s("Installed", "ติดตั้งเอง", "इंस्टॉल किए", "Terpasang", "المثبتة", "Đã cài", "ইনস্টল করা"),
    "f_sys" to s("System", "ระบบ", "सिस्टम", "Sistem", "النظام", "Hệ thống", "সিস্টেম"),
    "sleeping" to s("Sleeping", "หลับ", "सोया हुआ", "Tidur", "نائم", "Đang ngủ", "ঘুমন্ত"),
    "running" to s("Running", "ทำงานอยู่", "चल रहा", "Berjalan", "يعمل", "Đang chạy", "চলছে"),
    "syncing" to s("Syncing", "กำลังซิงค์", "सिंक हो रहा", "Menyinkron", "مزامنة", "Đang đồng bộ", "সিঙ্ক হচ্ছে"),
    "unmanageable" to s("Unmanageable", "จัดการไม่ได้", "प्रबंधन असंभव", "Tak Terkelola", "تعذّرت الإدارة", "Không quản lý được", "পরিচালনা অসম্ভব"),
    "sort_name" to s("Sort: Name", "เรียง: ชื่อ", "क्रम: नाम", "Urut: Nama", "ترتيب: الاسم", "Sắp xếp: Tên", "সাজান: নাম"),
    "sort_ram" to s("Sort: RAM", "เรียง: RAM", "क्रम: RAM", "Urut: RAM", "ترتيب: الذاكرة", "Sắp xếp: RAM", "সাজান: RAM"),
    "gentle" to s("Gentle", "นุ่มนวล", "सौम्य", "Lembut", "لطيف", "Nhẹ nhàng", "মৃদু"),
    "balanced" to s("Balanced", "สมดุล", "संतुलित", "Seimbang", "متوازن", "Cân bằng", "সুষম"),
    "extreme" to s("Extreme", "สุดขีด", "अत्यधिक", "Ekstrem", "شديد", "Tối đa", "চরম"),
    "gentle_d" to s("Puts the app to sleep. Doesn't kill it.", "ให้แอปหลับ ไม่ฆ่าแอป", "ऐप को सुलाता है, बंद नहीं करता", "Menidurkan aplikasi, tidak mematikan", "ينيم التطبيق دون إغلاقه", "Cho ứng dụng ngủ, không tắt", "অ্যাপকে ঘুম পাড়ায়, বন্ধ করে না"),
    "balanced_d" to s("Kill + sleep. Force stop when screen is off.", "ฆ่า+หลับ ปิดจอ=บังคับหยุด", "बंद+नींद; स्क्रीन ऑफ पर फ़ोर्स स्टॉप", "Matikan + tidur; layar mati = paksa berhenti", "إنهاء + نوم؛ إيقاف إجباري عند إطفاء الشاشة", "Tắt + ngủ; tắt màn hình = buộc dừng", "বন্ধ + ঘুম; স্ক্রিন অফে ফোর্স স্টপ"),
    "extreme_d" to s("Force Stop + AppOps restriction.", "บังคับหยุด + จำกัดด้วย AppOps", "फ़ोर्स स्टॉप + AppOps प्रतिबंध", "Paksa berhenti + batasan AppOps", "إيقاف إجباري + قيود AppOps", "Buộc dừng + hạn chế AppOps", "ফোর্স স্টপ + AppOps বিধিনিষেধ"),
    "recommended" to s("Recommended", "แนะนำ", "अनुशंसित", "Disarankan", "موصى به", "Khuyên dùng", "প্রস্তাবিত"),
    "rec_text" to s("Best balance: keeps occasional sync while avoiding battery drain.", "สมดุลที่สุด: ซิงค์ได้เป็นครั้งคราวและไม่กินแบต", "सबसे संतुलित: कभी-कभार सिंक और कम बैटरी खर्च", "Paling seimbang: tetap sinkron sesekali, hemat baterai", "الأنسب: مزامنة أحيانًا دون استنزاف البطارية", "Cân bằng nhất: vẫn đồng bộ thi thoảng, đỡ hao pin", "সবচেয়ে সুষম: মাঝে মাঝে সিঙ্ক, ব্যাটারি সাশ্রয়"),
    "timer" to s("Taming Timer", "ตัวจับเวลาควบคุม", "टेमिंग टाइमर", "Timer Pengendalian", "مؤقت التحكم", "Hẹn giờ kiểm soát", "নিয়ন্ত্রণ টাইমার"),
    "timer_d" to s("Time in background before taming", "เวลาที่อยู่เบื้องหลังก่อนถูกควบคุม", "नियंत्रण से पहले बैकग्राउंड में समय", "Waktu di latar belakang sebelum dikendalikan", "المدة في الخلفية قبل التحكم", "Thời gian chạy nền trước khi kiểm soát", "নিয়ন্ত্রণের আগে ব্যাকগ্রাউন্ডে সময়"),
    "ram_limit" to s("RAM Limit", "จำกัด RAM", "RAM सीमा", "Batas RAM", "حد الذاكرة", "Giới hạn RAM", "RAM সীমা"),
    "off" to s("Off", "ปิด", "बंद", "Mati", "إيقاف", "Tắt", "বন্ধ"),
    "cfg_n" to s("Configure %s Apps", "ตั้งค่า %s แอป", "%s ऐप्स कॉन्फ़िगर करें", "Atur %s Aplikasi", "إعداد %s تطبيقات", "Cấu hình %s ứng dụng", "%s টি অ্যাপ কনফিগার"),
    "cfg_one" to s("Configure background taming", "ตั้งค่าการควบคุมเบื้องหลัง", "बैकग्राउंड नियंत्रण सेट करें", "Atur pengendalian latar belakang", "إعداد التحكم بالخلفية", "Cấu hình kiểm soát nền", "ব্যাকগ্রাউন্ড নিয়ন্ত্রণ সেট করুন"),
    "apply_n" to s("Apply to %s Apps", "ใช้กับ %s แอป", "%s ऐप्स पर लागू करें", "Terapkan ke %s Aplikasi", "تطبيق على %s تطبيقات", "Áp dụng cho %s ứng dụng", "%s টি অ্যাপে প্রয়োগ"),
    "sync_now" to s("Sync Now", "ซิงค์ทันที", "अभी सिंक करें", "Sinkron Sekarang", "زامن الآن", "Đồng bộ ngay", "এখনই সিঙ্ক"),
    "save" to s("Save Settings", "บันทึกการตั้งค่า", "सेटिंग सहेजें", "Simpan Pengaturan", "حفظ الإعدادات", "Lưu cài đặt", "সেটিংস সংরক্ষণ"),
    "cancel" to s("Cancel", "ยกเลิก", "रद्द करें", "Batal", "إلغاء", "Hủy", "বাতিল"),
    "ok" to s("OK", "ตกลง", "ठीक है", "OK", "موافق", "OK", "ঠিক আছে"),
    "confirm" to s("Confirm", "ยืนยัน", "पुष्टि करें", "Konfirmasi", "تأكيد", "Xác nhận", "নিশ্চিত"),
    "sel_n" to s("%s Selected", "เลือก %s", "%s चयनित", "%s Dipilih", "تم تحديد %s", "Đã chọn %s", "%s নির্বাচিত"),
    "sel_hint" to s("Select apps to configure together (%s of %s)", "เลือกแอปที่จะตั้งค่าพร้อมกัน (%s จาก %s)", "साथ में कॉन्फ़िगर करने के लिए ऐप चुनें (%s/%s)", "Pilih aplikasi untuk diatur bersama (%s dari %s)", "اختر التطبيقات لإعدادها معًا (%s من %s)", "Chọn ứng dụng để cấu hình cùng lúc (%s/%s)", "একসাথে কনফিগার করতে অ্যাপ বাছুন (%s/%s)"),
    "m_info" to s("App info", "ดูข้อมูลแอป", "ऐप जानकारी", "Info aplikasi", "معلومات التطبيق", "Thông tin ứng dụng", "অ্যাপের তথ্য"),
    "m_sync" to s("Allow sync", "อนุญาตซิงค์ข้อมูล", "सिंक की अनुमति", "Izinkan sinkron", "السماح بالمزامنة", "Cho phép đồng bộ", "সিঙ্কের অনুমতি"),
    "m_remove" to s("Remove from list", "ออกจากรายการโหมดนี้", "सूची से हटाएं", "Hapus dari daftar", "إزالة من القائمة", "Xóa khỏi danh sách", "তালিকা থেকে সরান"),
    "m_protect" to s("Protect this app", "ป้องกันแอปนี้", "इस ऐप को सुरक्षित करें", "Lindungi aplikasi ini", "حماية هذا التطبيق", "Bảo vệ ứng dụng này", "এই অ্যাপ সুরক্ষিত করুন"),
    "m_retry" to s("Retry managing", "ลองจัดการอีกครั้ง", "फिर से प्रबंधित करें", "Coba kelola lagi", "إعادة المحاولة", "Thử quản lý lại", "আবার চেষ্টা করুন"),
    "m_pkg" to s("Package: %s (tap to copy)", "แพ็กเกจ: %s (แตะเพื่อคัดลอก)", "पैकेज: %s (कॉपी हेतु टैप)", "Paket: %s (ketuk untuk salin)", "الحزمة: %s (اضغط للنسخ)", "Gói: %s (chạm để chép)", "প্যাকেজ: %s (কপি করতে ট্যাপ)"),
    "copied" to s("Copied", "คัดลอกแล้ว", "कॉपी हुआ", "Disalin", "تم النسخ", "Đã chép", "কপি হয়েছে"),
    "add_apps" to s("Add apps", "เพิ่มแอป", "ऐप जोड़ें", "Tambah aplikasi", "إضافة تطبيقات", "Thêm ứng dụng", "অ্যাপ যোগ করুন"),
    "search" to s("Search", "ค้นหา", "खोजें", "Cari", "بحث", "Tìm kiếm", "অনুসন্ধান"),
    "locked" to s("Protected", "ป้องกันไว้", "सुरक्षित", "Dilindungi", "محمي", "Được bảo vệ", "সুরক্ষিত"),
    "sync_for" to s("Allow background sync for", "อนุญาตให้ซิงค์เบื้องหลังเป็นเวลา", "बैकग्राउंड सिंक की अनुमति (अवधि)", "Izinkan sinkron latar belakang selama", "السماح بالمزامنة في الخلفية لمدة", "Cho phép đồng bộ nền trong", "ব্যাকগ্রাউন্ড সিঙ্কের অনুমতি (সময়)"),
    "need_shz" to s("Shizuku is not connected", "Shizuku ยังไม่เชื่อมต่อ", "Shizuku कनेक्ट नहीं है", "Shizuku belum terhubung", "Shizuku غير متصل", "Shizuku chưa kết nối", "Shizuku সংযুক্ত নয়"),
    "no_apps" to s("No managed apps. Tap + to add.", "ยังไม่มีแอป กด + เพื่อเพิ่ม", "कोई ऐप नहीं। जोड़ने के लिए + दबाएं", "Belum ada aplikasi. Ketuk +", "لا توجد تطبيقات. اضغط + للإضافة", "Chưa có ứng dụng. Chạm + để thêm", "কোনো অ্যাপ নেই। যোগ করতে + চাপুন"),
    "a_stop" to s("force stop", "บังคับหยุด", "फ़ोर्स स्टॉप", "paksa berhenti", "إيقاف إجباري", "buộc dừng", "ফোর্স স্টপ"),
    "a_sleep" to s("sleep", "พักการทำงาน", "नींद", "tidurkan", "نوم", "cho ngủ", "ঘুম")
)

private val STR_B: Map<String, List<String>> = mapOf(
    "priv_title" to s("Privacy & Safety Notice", "นโยบายความเป็นส่วนตัวและข้อควรระวัง", "गोपनीयता और सुरक्षा सूचना", "Privasi & Peringatan Keamanan", "الخصوصية وتنبيهات السلامة", "Quyền riêng tư & lưu ý an toàn", "গোপনীয়তা ও সতর্কতা"),
    "priv_body" to s("AppTamer has no ads, no analytics and no internet permission. Your app list, settings and logs never leave this device. It uses Shizuku to run the system commands you configure.",
        "AppTamer ไม่มีโฆษณา ไม่เก็บสถิติการใช้งาน และไม่ขอสิทธิ์อินเทอร์เน็ต รายชื่อแอป การตั้งค่า และบันทึกจะอยู่ในเครื่องนี้เท่านั้น แอปใช้ Shizuku เพื่อรันคำสั่งระบบตามที่คุณตั้งค่า",
        "AppTamer में कोई विज्ञापन, एनालिटिक्स या इंटरनेट अनुमति नहीं है। ऐप सूची, सेटिंग और लॉग इसी डिवाइस पर रहते हैं। यह आपकी सेटिंग के अनुसार सिस्टम कमांड चलाने के लिए Shizuku का उपयोग करता है।",
        "AppTamer tanpa iklan, tanpa analitik, dan tanpa izin internet. Daftar aplikasi, pengaturan, dan log hanya ada di perangkat ini. Aplikasi memakai Shizuku untuk menjalankan perintah sistem sesuai pengaturan Anda.",
        "لا يحتوي AppTamer على إعلانات أو تحليلات أو إذن إنترنت. تبقى قائمة التطبيقات والإعدادات والسجلات على هذا الجهاز فقط. يستخدم Shizuku لتنفيذ أوامر النظام التي تضبطها.",
        "AppTamer không có quảng cáo, không phân tích dữ liệu và không có quyền internet. Danh sách ứng dụng, cài đặt và nhật ký chỉ nằm trên thiết bị này. Ứng dụng dùng Shizuku để chạy các lệnh hệ thống do bạn cấu hình.",
        "AppTamer-এ কোনো বিজ্ঞাপন, অ্যানালিটিক্স বা ইন্টারনেট অনুমতি নেই। অ্যাপ তালিকা, সেটিংস ও লগ শুধু এই ডিভাইসেই থাকে। আপনার সেট করা সিস্টেম কমান্ড চালাতে এটি Shizuku ব্যবহার করে।"),
    "caution" to s("Please be careful", "โปรดระวังในการใช้งาน", "कृपया सावधानी बरतें", "Harap berhati-hati", "يرجى الحذر", "Xin lưu ý", "অনুগ্রহ করে সতর্ক থাকুন"),
    "c1" to s("Force-stopped apps will not receive push notifications, messages or alarms until opened again.", "แอปที่ถูกบังคับหยุดจะไม่ได้รับการแจ้งเตือน ข้อความ หรือปลุก จนกว่าจะเปิดใหม่", "फ़ोर्स स्टॉप किए गए ऐप दोबारा खोलने तक नोटिफ़िकेशन, संदेश या अलार्म नहीं पाएंगे", "Aplikasi yang dipaksa berhenti tidak menerima notifikasi, pesan, atau alarm sampai dibuka lagi", "التطبيقات المُوقَفة إجباريًا لن تستقبل الإشعارات أو الرسائل أو المنبهات حتى تُفتح مجددًا", "Ứng dụng bị buộc dừng sẽ không nhận thông báo, tin nhắn hay báo thức cho đến khi mở lại", "ফোর্স স্টপ করা অ্যাপ আবার না খোলা পর্যন্ত নোটিফিকেশন, বার্তা বা অ্যালার্ম পাবে না"),
    "c2" to s("Do not manage banking, OTP, alarm or messaging apps you depend on.", "อย่าใส่แอปธนาคาร OTP นาฬิกาปลุก หรือแชตที่คุณต้องพึ่งพา", "जिन बैंकिंग, OTP, अलार्म या मैसेजिंग ऐप पर निर्भर हैं उन्हें न जोड़ें", "Jangan kelola aplikasi bank, OTP, alarm, atau pesan yang Anda andalkan", "لا تُدر تطبيقات البنوك أو OTP أو المنبه أو المراسلة التي تعتمد عليها", "Đừng quản lý ứng dụng ngân hàng, OTP, báo thức, nhắn tin quan trọng", "ব্যাংক, OTP, অ্যালার্ম বা মেসেজিং অ্যাপ যোগ করবেন না"),
    "c3" to s("Core system apps are protected by default, but some ROMs behave differently. If something breaks, use Restore All in Settings.", "แอประบบหลักถูกป้องกันไว้เป็นค่าเริ่มต้น แต่บางรอมทำงานต่างกัน หากมีปัญหาให้กด คืนค่าทั้งหมด ในตั้งค่า", "मुख्य सिस्टम ऐप डिफ़ॉल्ट रूप से सुरक्षित हैं, पर कुछ ROM अलग व्यवहार करते हैं। कुछ बिगड़े तो सेटिंग में सब पुनर्स्थापित करें दबाएं।", "Aplikasi sistem inti dilindungi secara default, tetapi beberapa ROM berbeda. Jika ada masalah, gunakan Pulihkan Semua di Pengaturan.", "تطبيقات النظام الأساسية محمية افتراضيًا لكن بعض الأنظمة تتصرف بشكل مختلف. إذا حدث خلل فاستخدم استعادة الكل من الإعدادات.", "Ứng dụng hệ thống cốt lõi được bảo vệ mặc định nhưng một số ROM hoạt động khác. Nếu có lỗi, hãy dùng Khôi phục tất cả trong Cài đặt.", "মূল সিস্টেম অ্যাপ ডিফল্টভাবে সুরক্ষিত, তবে কিছু রম আলাদা আচরণ করে। সমস্যা হলে সেটিংসে সব পুনরুদ্ধার চাপুন।"),
    "c4" to s("Some phones (Xiaomi, Oppo, etc.) may block commands. Failures are recorded in Logs.", "บางเครื่อง (Xiaomi, Oppo ฯลฯ) อาจบล็อกคำสั่ง ความล้มเหลวจะแสดงในบันทึก", "कुछ फ़ोन (Xiaomi, Oppo आदि) कमांड रोक सकते हैं। विफलताएं लॉग में दिखेंगी।", "Beberapa ponsel (Xiaomi, Oppo, dll.) dapat memblokir perintah. Kegagalan dicatat di Log.", "قد تمنع بعض الهواتف (Xiaomi وOppo وغيرها) الأوامر. تُسجَّل الإخفاقات في السجلات.", "Một số máy (Xiaomi, Oppo, v.v.) có thể chặn lệnh. Lỗi sẽ được ghi trong Nhật ký.", "কিছু ফোন (Xiaomi, Oppo ইত্যাদি) কমান্ড আটকাতে পারে। ব্যর্থতা লগে দেখা যাবে।"),
    "c8" to s("Use this app with care. Start with apps you installed yourself and choose carefully. Pick a preinstalled system app only if it is an ad app you don't need. Never pick Android System WebView, Android System or your Launcher. Once again: choose your apps carefully.", "โปรดใช้งานแอปอย่างระมัดระวัง แนะนำให้เลือกแอปที่ติดตั้งเองก่อนและเลือกให้ดี หากจะเลือกแอประบบที่ติดมากับเครื่อง ให้เลือกเฉพาะแอปโฆษณาที่ไม่ต้องใช้ ห้ามเลือก Android System WebView, ระบบ Android (Android System) หรือ Launcher ย้ำอีกครั้ง โปรดเลือกแอปอย่างดี", "इस ऐप का सावधानी से उपयोग करें। पहले खुद इंस्टॉल किए ऐप चुनें और सोच-समझकर चुनें। पहले से मौजूद सिस्टम ऐप तभी चुनें जब वह अनावश्यक विज्ञापन ऐप हो। Android System WebView, Android System या Launcher कभी न चुनें। फिर से: ऐप ध्यान से चुनें।", "Gunakan aplikasi ini dengan hati-hati. Mulailah dari aplikasi yang Anda pasang sendiri dan pilih dengan cermat. Pilih aplikasi sistem bawaan hanya jika itu aplikasi iklan yang tidak diperlukan. Jangan pilih Android System WebView, Android System, atau Launcher. Sekali lagi: pilih aplikasi dengan cermat.", "استخدم هذا التطبيق بحذر. ابدأ بالتطبيقات التي ثبّتّها بنفسك واختر بعناية. لا تختر تطبيق نظام مثبتًا مسبقًا إلا إذا كان تطبيق إعلانات لا تحتاجه. لا تختر أبدًا Android System WebView أو Android System أو Launcher. مرة أخرى: اختر تطبيقاتك بعناية.", "Hãy dùng ứng dụng này cẩn thận. Nên chọn ứng dụng do bạn tự cài trước và chọn kỹ. Chỉ chọn ứng dụng hệ thống cài sẵn nếu đó là ứng dụng quảng cáo không cần thiết. Tuyệt đối không chọn Android System WebView, Android System hoặc Launcher. Nhắc lại: hãy chọn ứng dụng thật kỹ.", "অ্যাপটি সাবধানে ব্যবহার করুন। আগে নিজে ইনস্টল করা অ্যাপ বেছে নিন এবং ভেবে বাছুন। ফোনে আগে থেকে থাকা সিস্টেম অ্যাপ কেবল অপ্রয়োজনীয় বিজ্ঞাপন অ্যাপ হলেই বাছুন। Android System WebView, Android System বা Launcher কখনো বাছবেন না। আবারও বলছি: অ্যাপ ভালো করে বাছুন।"),
    "c5" to s("Before deleting or updating AppTamer: 1) start Shizuku 2) check that AppTamer shows Connected 3) go to Settings, Restore All 4) then delete or update. Restrictions are stored in Android, so they stay even after AppTamer is removed.", "ก่อนลบหรืออัปเดต AppTamer: 1) เปิด Shizuku 2) ดูว่าแอปขึ้นว่าเชื่อมต่อแล้ว 3) ไปที่ ตั้งค่า แล้วกด คืนค่าทั้งหมด 4) จึงลบหรืออัปเดต เพราะข้อจำกัดถูกบันทึกไว้ในระบบ Android แม้ลบแอปแล้วก็ยังค้างอยู่", "AppTamer हटाने या अपडेट करने से पहले: 1) Shizuku चालू करें 2) देखें कि ऐप में कनेक्टेड दिखे 3) सेटिंग्स में सब पुनर्स्थापित करें दबाएं 4) फिर हटाएं या अपडेट करें। प्रतिबंध Android में सहेजे जाते हैं, इसलिए ऐप हटाने पर भी बने रहते हैं।", "Sebelum menghapus atau memperbarui AppTamer: 1) jalankan Shizuku 2) pastikan AppTamer menampilkan Terhubung 3) buka Pengaturan, Pulihkan Semua 4) baru hapus atau perbarui. Pembatasan disimpan di Android, jadi tetap ada meski AppTamer dihapus.", "قبل حذف AppTamer أو تحديثه: 1) شغّل Shizuku ‏2) تأكد أن التطبيق يظهر متصلًا 3) من الإعدادات اضغط استعادة الكل 4) ثم احذف أو حدّث. القيود محفوظة في Android وتبقى حتى بعد إزالة التطبيق.", "Trước khi xóa hoặc cập nhật AppTamer: 1) chạy Shizuku 2) kiểm tra ứng dụng báo đã kết nối 3) vào Cài đặt, nhấn Khôi phục tất cả 4) rồi mới xóa hoặc cập nhật. Hạn chế được lưu trong Android nên vẫn còn dù đã gỡ ứng dụng.", "AppTamer মোছা বা আপডেটের আগে: 1) Shizuku চালু করুন 2) অ্যাপে সংযুক্ত দেখাচ্ছে কিনা দেখুন 3) সেটিংসে গিয়ে সব পুনরুদ্ধার চাপুন 4) তারপর মুছুন বা আপডেট করুন। বিধিনিষেধ Android-এ সংরক্ষিত থাকে, তাই অ্যাপ সরালেও থেকে যায়।"),
    "c6" to s("After restarting your phone, start Shizuku again. Until then no app is controlled.", "หลังรีสตาร์ทเครื่องต้องเปิด Shizuku ใหม่ ไม่เช่นนั้นจะไม่มีแอปใดถูกควบคุม", "फ़ोन रीस्टार्ट करने के बाद Shizuku फिर चालू करें। तब तक कोई ऐप नियंत्रित नहीं होगा।", "Setelah ponsel dimulai ulang, jalankan Shizuku lagi. Sebelum itu tidak ada aplikasi yang dikendalikan.", "بعد إعادة تشغيل الهاتف شغّل Shizuku من جديد. وحتى ذلك الحين لا يتم التحكم بأي تطبيق.", "Sau khi khởi động lại máy, hãy chạy lại Shizuku. Trước đó không ứng dụng nào được kiểm soát.", "ফোন রিস্টার্টের পর Shizuku আবার চালু করুন। ততক্ষণ কোনো অ্যাপ নিয়ন্ত্রিত হবে না।"),
    "c7" to s("Time schedule, low battery rule and advanced commands can silence notifications or alarms, or make apps crash.", "ตั้งเวลาตามช่วงวัน กฎแบตต่ำ และคำสั่งขั้นสูง อาจทำให้แจ้งเตือนหรือปลุกไม่ดัง หรือแอปเด้ง", "समय शेड्यूल, कम बैटरी नियम और उन्नत कमांड से नोटिफ़िकेशन या अलार्म बंद हो सकते हैं या ऐप क्रैश हो सकते हैं।", "Jadwal waktu, aturan baterai rendah, dan perintah lanjutan dapat membungkam notifikasi atau alarm, atau membuat aplikasi crash.", "قد تؤدي الجدولة الزمنية وقاعدة البطارية المنخفضة والأوامر المتقدمة إلى إسكات الإشعارات أو المنبهات أو تعطّل التطبيقات.", "Lịch theo giờ, quy tắc pin yếu và lệnh nâng cao có thể làm mất thông báo hoặc báo thức, hoặc khiến ứng dụng bị văng.", "সময়সূচি, কম ব্যাটারি নিয়ম ও উন্নত কমান্ড নোটিফিকেশন বা অ্যালার্ম বন্ধ করতে পারে, বা অ্যাপ ক্র্যাশ করাতে পারে।"),
    "agree" to s("I understand and accept", "ฉันเข้าใจและยอมรับ", "मैं समझता/समझती हूँ और स्वीकार करता/करती हूँ", "Saya mengerti dan setuju", "أفهم وأوافق", "Tôi hiểu và đồng ý", "আমি বুঝেছি ও সম্মত"),
    "stats" to s("Statistics", "สถิติ", "आँकड़े", "Statistik", "الإحصائيات", "Thống kê", "পরিসংখ্যান"),
    "export" to s("Export", "ส่งออก", "निर्यात", "Ekspor", "تصدير", "Xuất", "এক্সপোর্ট"),
    "clear" to s("Clear", "ล้าง", "साफ़ करें", "Hapus", "مسح", "Xóa", "মুছুন"),
    "no_logs" to s("No logs yet", "ยังไม่มีบันทึก", "अभी कोई लॉग नहीं", "Belum ada log", "لا سجلات بعد", "Chưa có nhật ký", "এখনো কোনো লগ নেই"),
    "st_actions" to s("Actions: %s", "ดำเนินการ: %s ครั้ง", "कार्य: %s", "Tindakan: %s", "الإجراءات: %s", "Số lần xử lý: %s", "কাজ: %s"),
    "st_ram" to s("RAM freed: ~%s MB", "RAM ที่คืน: ~%s MB", "मुक्त RAM: ~%s MB", "RAM dibebaskan: ~%s MB", "الذاكرة المحررة: ~%s MB", "RAM giải phóng: ~%s MB", "মুক্ত RAM: ~%s MB"),
    "st_fail" to s("Unmanageable apps: %s", "แอปที่จัดการไม่ได้: %s", "प्रबंधन से बाहर ऐप: %s", "Aplikasi tak terkelola: %s", "تطبيقات تعذّرت إدارتها: %s", "Ứng dụng không quản lý được: %s", "পরিচালনা অসম্ভব অ্যাপ: %s"),
    "lg_tame" to s("Tamed (%s)", "ควบคุมแล้ว (%s)", "नियंत्रित (%s)", "Dikendalikan (%s)", "تم التحكم (%s)", "Đã kiểm soát (%s)", "নিয়ন্ত্রিত (%s)"),
    "lg_screen" to s("Screen off → stopped (%s)", "ปิดจอ → หยุดแอป (%s)", "स्क्रीन बंद → रोका (%s)", "Layar mati → dihentikan (%s)", "إطفاء الشاشة ← تم الإيقاف (%s)", "Tắt màn hình → đã dừng (%s)", "স্ক্রিন অফ → বন্ধ (%s)"),
    "lg_ram" to s("RAM %s MB exceeded limit %s MB → %s", "RAM %s MB เกินกำหนด %s MB → %s", "RAM %s MB सीमा %s MB से अधिक → %s", "RAM %s MB melebihi batas %s MB → %s", "الذاكرة %s MB تجاوزت %s MB ← %s", "RAM %s MB vượt giới hạn %s MB → %s", "RAM %s MB সীমা %s MB ছাড়িয়েছে → %s"),
    "lg_escape" to s("Escaped control (%s/%s)", "หลุดการควบคุม (%s/%s)", "नियंत्रण से बाहर (%s/%s)", "Lolos kendali (%s/%s)", "خرج عن السيطرة (%s/%s)", "Thoát kiểm soát (%s/%s)", "নিয়ন্ত্রণের বাইরে (%s/%s)"),
    "lg_giveup" to s("Cannot be managed — stopped managing this app", "จัดการไม่ได้ — หยุดจัดการแอปนี้", "प्रबंधित नहीं हो सका — प्रबंधन बंद", "Tidak dapat dikelola — pengelolaan dihentikan", "تعذّرت إدارته — توقفت الإدارة", "Không thể quản lý — đã ngừng quản lý", "পরিচালনা সম্ভব নয় — বন্ধ করা হলো"),
    "lg_sync" to s("Sync allowed for %s", "อนุญาตซิงค์ %s", "%s के लिए सिंक की अनुमति", "Sinkron diizinkan %s", "سُمحت المزامنة لمدة %s", "Cho phép đồng bộ %s", "%s সিঙ্কের অনুমতি"),
    "lg_sync_end" to s("Sync ended", "จบการซิงค์", "सिंक समाप्त", "Sinkron selesai", "انتهت المزامنة", "Kết thúc đồng bộ", "সিঙ্ক শেষ"),
    "lg_restore" to s("Restrictions removed", "ปลดข้อจำกัดแล้ว", "प्रतिबंध हटाए गए", "Pembatasan dilepas", "أُزيلت القيود", "Đã gỡ hạn chế", "বিধিনিষেধ সরানো হয়েছে"),
    "lg_fail" to s("Command failed: %s", "คำสั่งล้มเหลว: %s", "कमांड विफल: %s", "Perintah gagal: %s", "فشل الأمر: %s", "Lệnh thất bại: %s", "কমান্ড ব্যর্থ: %s"),
    "lg_shz_up" to s("Shizuku connected", "Shizuku เชื่อมต่อแล้ว", "Shizuku कनेक्ट हुआ", "Shizuku terhubung", "تم اتصال Shizuku", "Shizuku đã kết nối", "Shizuku সংযুক্ত হয়েছে"),
    "lg_shz_down" to s("Shizuku disconnected", "Shizuku หลุดการเชื่อมต่อ", "Shizuku डिस्कनेक्ट हुआ", "Shizuku terputus", "انقطع اتصال Shizuku", "Shizuku ngắt kết nối", "Shizuku বিচ্ছিন্ন হয়েছে"),
    "language" to s("Language", "ภาษา", "भाषा", "Bahasa", "اللغة", "Ngôn ngữ", "ভাষা"),
    "sec_general" to s("General", "ทั่วไป", "सामान्य", "Umum", "عام", "Chung", "সাধারণ"),
    "sec_protect" to s("Protection", "การป้องกัน", "सुरक्षा", "Perlindungan", "الحماية", "Bảo vệ", "সুরক্ষা"),
    "monitor" to s("Background monitoring", "เฝ้าดูเบื้องหลัง (Foreground Service)", "बैकग्राउंड निगरानी", "Pemantauan latar belakang", "المراقبة في الخلفية", "Giám sát nền", "ব্যাকগ্রাউন্ড মনিটরিং"),
    "monitor_d" to s("Shows a persistent notification so the system doesn't kill AppTamer.", "แสดงแจ้งเตือนถาวรเพื่อไม่ให้ระบบฆ่า AppTamer", "स्थायी नोटिफ़िकेशन ताकि सिस्टम AppTamer को बंद न करे", "Notifikasi tetap agar AppTamer tidak dimatikan sistem", "إشعار دائم لمنع النظام من إغلاق AppTamer", "Thông báo cố định để hệ thống không tắt AppTamer", "স্থায়ী নোটিফিকেশন যাতে সিস্টেম AppTamer বন্ধ না করে"),
    "prot_active" to s("Don't touch active apps", "ไม่แตะแอปที่กำลังใช้งาน", "सक्रिय ऐप को न छुएं", "Jangan sentuh aplikasi aktif", "عدم المساس بالتطبيقات النشطة", "Không chạm ứng dụng đang hoạt động", "সক্রিয় অ্যাপে হাত দেবে না"),
    "prot_active_d" to s("Skips apps playing music, in a call or navigating.", "ข้ามแอปที่เล่นเพลง กำลังโทร หรือนำทาง", "संगीत, कॉल या नेविगेशन वाले ऐप छोड़ता है", "Lewati aplikasi yang memutar musik, menelepon, atau navigasi", "يتجاوز التطبيقات التي تشغّل موسيقى أو في مكالمة أو للملاحة", "Bỏ qua ứng dụng đang phát nhạc, gọi điện hoặc dẫn đường", "মিউজিক, কল বা নেভিগেশনের অ্যাপ বাদ দেয়"),
    "ram_int" to s("RAM check interval", "รอบตรวจ RAM", "RAM जांच अंतराल", "Interval cek RAM", "فاصل فحص الذاكرة", "Chu kỳ kiểm tra RAM", "RAM পরীক্ষার ব্যবধান"),
    "prot_apps" to s("Protected apps", "แอปที่ห้ามแตะ", "सुरक्षित ऐप्स", "Aplikasi terlindungi", "التطبيقات المحمية", "Ứng dụng được bảo vệ", "সুরক্ষিত অ্যাপ"),
    "prot_apps_d" to s("Never managed. Core system apps are always protected.", "ไม่ถูกจัดการเด็ดขาด แอประบบสำคัญถูกป้องกันเสมอ", "कभी प्रबंधित नहीं। मुख्य सिस्टम ऐप हमेशा सुरक्षित", "Tidak pernah dikelola. Aplikasi sistem inti selalu dilindungi", "لا تُدار أبدًا. تطبيقات النظام الأساسية محمية دائمًا", "Không bao giờ bị quản lý. Ứng dụng hệ thống cốt lõi luôn được bảo vệ", "কখনো পরিচালিত হয় না। মূল সিস্টেম অ্যাপ সবসময় সুরক্ষিত"),
    "sec_auto" to s("Automation", "อัตโนมัติ", "ऑटोमेशन", "Otomatisasi", "الأتمتة", "Tự động hóa", "স্বয়ংক্রিয়"),
    "sched" to s("Time schedule", "ตั้งเวลาตามช่วงวัน", "समय-आधारित शेड्यूल", "Jadwal waktu", "جدول زمني", "Lịch theo giờ", "সময়সূচি"),
    "sched_d" to s("Force Extreme mode during this time window.", "บังคับใช้โหมดสุดขีดในช่วงเวลานี้", "इस समय में अत्यधिक मोड लागू", "Paksa mode Ekstrem pada rentang waktu ini", "فرض الوضع الشديد خلال هذه الفترة", "Ép dùng chế độ Tối đa trong khung giờ này", "এই সময়ে চরম মোড জোর করে চালায়"),
    "from" to s("From", "ตั้งแต่", "से", "Dari", "من", "Từ", "থেকে"),
    "to" to s("To", "ถึง", "तक", "Sampai", "إلى", "Đến", "পর্যন্ত"),
    "batt" to s("Low battery rule", "เงื่อนไขแบตเตอรี่", "कम बैटरी नियम", "Aturan baterai rendah", "قاعدة البطارية المنخفضة", "Quy tắc pin yếu", "কম ব্যাটারি নিয়ম"),
    "batt_d" to s("Switch to Extreme when battery is at or below:", "สลับเป็นสุดขีดเมื่อแบตเหลือไม่เกิน:", "बैटरी इतनी या कम होने पर अत्यधिक मोड:", "Beralih ke Ekstrem saat baterai ≤", "التبديل إلى الشديد عند البطارية ≤", "Chuyển sang Tối đa khi pin ≤", "ব্যাটারি এর নিচে গেলে চরম মোড:"),
    "profiles" to s("Profiles", "โปรไฟล์", "प्रोफ़ाइल", "Profil", "الملفات الشخصية", "Hồ sơ", "প্রোফাইল"),
    "profiles_d" to s("Save and apply sets of apps and modes in one tap.", "บันทึกและใช้ชุดแอป+โหมดได้ในแตะเดียว", "ऐप और मोड का सेट एक टैप में सहेजें/लागू करें", "Simpan dan terapkan set aplikasi & mode sekali ketuk", "احفظ وطبّق مجموعات التطبيقات والأوضاع بنقرة", "Lưu và áp dụng bộ ứng dụng + chế độ chỉ một chạm", "অ্যাপ ও মোডের সেট এক ট্যাপে সংরক্ষণ/প্রয়োগ"),
    "save_cur" to s("Save current", "บันทึกชุดปัจจุบัน", "वर्तमान सहेजें", "Simpan saat ini", "حفظ الحالي", "Lưu hiện tại", "বর্তমান সংরক্ষণ"),
    "pname" to s("Profile name", "ชื่อโปรไฟล์", "प्रोफ़ाइल नाम", "Nama profil", "اسم الملف", "Tên hồ sơ", "প্রোফাইলের নাম"),
    "apply" to s("Apply", "ใช้", "लागू करें", "Terapkan", "تطبيق", "Áp dụng", "প্রয়োগ"),
    "done" to s("Done", "เสร็จแล้ว", "हो गया", "Selesai", "تم", "Xong", "সম্পন্ন"),
    "sec_data" to s("Data", "ข้อมูล", "डेटा", "Data", "البيانات", "Dữ liệu", "ডেটা"),
    "backup" to s("Back up settings", "สำรองการตั้งค่า", "सेटिंग बैकअप", "Cadangkan pengaturan", "نسخ احتياطي للإعدادات", "Sao lưu cài đặt", "সেটিংস ব্যাকআপ"),
    "import" to s("Import settings", "นำเข้าการตั้งค่า", "सेटिंग आयात करें", "Impor pengaturan", "استيراد الإعدادات", "Nhập cài đặt", "সেটিংস ইমপোর্ট"),
    "imported" to s("Imported", "นำเข้าแล้ว", "आयात हुआ", "Diimpor", "تم الاستيراد", "Đã nhập", "ইমপোর্ট হয়েছে"),
    "restore_all" to s("Restore All", "คืนค่าทั้งหมด", "सब पुनर्स्थापित करें", "Pulihkan Semua", "استعادة الكل", "Khôi phục tất cả", "সব পুনরুদ্ধার"),
    "restore_d" to s("Press before deleting or updating AppTamer (Shizuku must be running). Removes all restrictions and AppOps commands and clears the list.", "กดก่อนลบหรืออัปเดตแอป (ต้องเปิด Shizuku ก่อน) จะล้างข้อจำกัดและคำสั่ง AppOps ทั้งหมด และล้างรายการแอป", "ऐप हटाने या अपडेट करने से पहले दबाएं (Shizuku चालू होना चाहिए)। सभी प्रतिबंध और AppOps कमांड हटाकर सूची खाली करता है।", "Tekan sebelum menghapus atau memperbarui aplikasi (Shizuku harus aktif). Menghapus semua pembatasan dan perintah AppOps serta mengosongkan daftar.", "اضغط قبل حذف التطبيق أو تحديثه (يجب تشغيل Shizuku). يزيل كل القيود وأوامر AppOps ويفرغ القائمة.", "Nhấn trước khi xóa hoặc cập nhật ứng dụng (Shizuku phải đang chạy). Gỡ mọi hạn chế, lệnh AppOps và xóa danh sách.", "অ্যাপ মোছা বা আপডেটের আগে চাপুন (Shizuku চালু থাকতে হবে)। সব বিধিনিষেধ ও AppOps কমান্ড সরিয়ে তালিকা খালি করে।"),
    "restore_q" to s("Restore all apps to default and clear the list?", "คืนค่าแอปทั้งหมดเป็นค่าเริ่มต้นและล้างรายการ?", "सभी ऐप डिफ़ॉल्ट पर लौटाएं और सूची साफ करें?", "Pulihkan semua aplikasi ke default dan kosongkan daftar?", "استعادة كل التطبيقات للوضع الافتراضي ومسح القائمة؟", "Khôi phục mặc định và xóa danh sách?", "সব অ্যাপ ডিফল্টে ফেরাবেন ও তালিকা মুছবেন?"),
    "about" to s("AppTamer • no ads • no internet permission", "AppTamer • ไม่มีโฆษณา • ไม่ขอสิทธิ์อินเทอร์เน็ต", "AppTamer • विज्ञापन नहीं • इंटरनेट अनुमति नहीं", "AppTamer • tanpa iklan • tanpa izin internet", "AppTamer • بلا إعلانات • بلا إذن إنترنت", "AppTamer • không quảng cáo • không quyền internet", "AppTamer • বিজ্ঞাপন নেই • ইন্টারনেট অনুমতি নেই"),
    "notif_title" to s("AppTamer is active", "AppTamer กำลังทำงาน", "AppTamer सक्रिय है", "AppTamer aktif", "AppTamer نشط", "AppTamer đang hoạt động", "AppTamer সক্রিয়"),
    "notif_text" to s("Managing %s apps", "กำลังจัดการ %s แอป", "%s ऐप प्रबंधित", "Mengelola %s aplikasi", "إدارة %s تطبيقات", "Đang quản lý %s ứng dụng", "%s টি অ্যাপ পরিচালনা"),
    "notif_shz" to s("Shizuku disconnected — taming paused", "Shizuku หลุด — หยุดควบคุมชั่วคราว", "Shizuku डिस्कनेक्ट — नियंत्रण रुका", "Shizuku terputus — pengendalian dijeda", "انقطع Shizuku — توقف التحكم مؤقتًا", "Shizuku ngắt kết nối — tạm dừng", "Shizuku বিচ্ছিন্ন — নিয়ন্ত্রণ বিরতি"),
    "notif_giveup" to s("Cannot manage %s — stopped", "จัดการ %s ไม่ได้ — หยุดแล้ว", "%s प्रबंधित नहीं हो सका", "Tidak dapat mengelola %s — dihentikan", "تعذّرت إدارة %s", "Không quản lý được %s", "%s পরিচালনা করা যায়নি")
)

private val STR_C: Map<String, List<String>> = mapOf(
    "working" to s("Please wait, managing...", "โปรดรอสักครู่ กำลังจัดการ...", "कृपया प्रतीक्षा करें, प्रबंधित किया जा रहा है...", "Mohon tunggu, sedang mengelola...", "يرجى الانتظار، جارٍ التحكم...", "Vui lòng chờ, đang xử lý...", "অনুগ্রহ করে অপেক্ষা করুন, পরিচালনা হচ্ছে..."),
    "done_managed" to s("App managed", "จัดการแอปเรียบร้อยแล้ว", "ऐप प्रबंधित हो गया", "Aplikasi sudah dikelola", "تمت إدارة التطبيق", "Đã quản lý ứng dụng", "অ্যাপ পরিচালিত হয়েছে"),
    "cant_manage" to s("Cannot manage — check Logs!", "ไม่สามารถจัดการได้ ไปดูที่ประวัติการบันทึก!", "प्रबंधन संभव नहीं — लॉग देखें!", "Tidak dapat dikelola — lihat Log!", "تعذّرت الإدارة — راجع السجلات!", "Không thể quản lý — xem Nhật ký!", "পরিচালনা সম্ভব নয় — লগ দেখুন!"),
    "in_use" to s("In use", "กำลังใช้งาน", "उपयोग में", "Sedang dipakai", "قيد الاستخدام", "Đang dùng", "ব্যবহারে আছে"),
    "st_stopped" to s("Not running", "ไม่ได้ทำงาน", "चल नहीं रहा", "Tidak berjalan", "لا يعمل", "Không chạy", "চলছে না"),
    "st_frozen" to s("Frozen by command", "ถูกแช่แข็งด้วยคำสั่ง", "कमांड से फ्रीज़", "Dibekukan oleh perintah", "مُجمَّد بالأمر", "Bị đóng băng bằng lệnh", "কমান্ডে ফ্রিজ করা"),
    "ram_now" to s("RAM %s MB", "RAM %s MB", "RAM %s MB", "RAM %s MB", "RAM %s MB", "RAM %s MB", "RAM %s MB"),
    "ram_lim" to s("RAM %s / %s MB", "RAM %s / %s MB", "RAM %s / %s MB", "RAM %s / %s MB", "RAM %s / %s MB", "RAM %s / %s MB", "RAM %s / %s MB"),
    "sync_left" to s("Syncing, %s left", "กำลังซิงค์ เหลือ %s", "सिंक हो रहा, %s शेष", "Menyinkron, sisa %s", "مزامنة، متبقٍ %s", "Đang đồng bộ, còn %s", "সিঙ্ক চলছে, %s বাকি"),
    "st_ctrl" to s("Controlled", "ถูกควบคุมแล้ว", "नियंत्रित", "Terkendali", "تحت التحكم", "Đã kiểm soát", "নিয়ন্ত্রিত"),
    "lg_unfreeze" to s("Restored from freeze", "คืนค่าการแช่แข็งแล้ว", "फ्रीज़ से बहाल", "Dipulihkan dari pembekuan", "استُعيد من التجميد", "Đã khôi phục khỏi đóng băng", "ফ্রিজ থেকে ফেরানো হয়েছে"),
    "lg_newstop" to s("Force stopped new app", "บังคับหยุดแอปใหม่แล้ว", "नए ऐप को फ़ोर्स स्टॉप किया", "Aplikasi baru dipaksa berhenti", "تم إيقاف التطبيق الجديد إجباريًا", "Đã buộc dừng ứng dụng mới", "নতুন অ্যাপ ফোর্স স্টপ হয়েছে"),
    "new_q" to s("Is this an app you just downloaded? Force stop it now?", "นี่คือแอปที่คุณดาวน์โหลดใช่ไหม ต้องการบังคับหยุดตอนนี้หรือไม่", "क्या यह वही ऐप है जो आपने अभी डाउनलोड किया? अभी फ़ोर्स स्टॉप करें?", "Apakah ini aplikasi yang baru Anda unduh? Paksa berhenti sekarang?", "هل هذا تطبيق قمت بتنزيله للتو؟ هل تريد إيقافه إجباريًا الآن؟", "Đây có phải ứng dụng bạn vừa tải? Buộc dừng ngay bây giờ?", "এটি কি আপনার এইমাত্র ডাউনলোড করা অ্যাপ? এখনই ফোর্স স্টপ করবেন?"),
    "yes" to s("Yes", "ใช่", "हाँ", "Ya", "نعم", "Có", "হ্যাঁ"),
    "no" to s("No", "ไม่", "नहीं", "Tidak", "لا", "Không", "না"),
    "add_ctl" to s("Add to control", "เพิ่มเข้ารายการควบคุม", "नियंत्रण में जोड़ें", "Tambah ke kontrol", "إضافة للتحكم", "Thêm vào kiểm soát", "নিয়ন্ত্রণে যোগ করুন"),
    "new_alert" to s("Alert on new apps", "แจ้งเตือนเมื่อติดตั้งแอปใหม่", "नए ऐप पर अलर्ट", "Peringatan aplikasi baru", "تنبيه عند تثبيت تطبيق جديد", "Cảnh báo ứng dụng mới", "নতুন অ্যাপে সতর্কতা"),
    "new_alert_d" to s("Asks whether to force stop an app right after you install it.", "ถามว่าจะบังคับหยุดแอปทันทีหลังติดตั้งหรือไม่", "इंस्टॉल के तुरंत बाद फ़ोर्स स्टॉप करने के बारे में पूछता है", "Menanyakan apakah aplikasi dipaksa berhenti setelah dipasang", "يسأل عن إيقاف التطبيق إجباريًا بعد تثبيته مباشرة", "Hỏi có buộc dừng ứng dụng ngay sau khi cài không", "ইনস্টলের পরই ফোর্স স্টপ করবেন কিনা জিজ্ঞাসা করে"),
    "wd" to s("Watchdog", "หมาเฝ้าบ้าน", "वॉचडॉग", "Anjing Penjaga", "الحارس", "Chó giữ nhà", "ওয়াচডগ"),
    "wd_d" to s("High-priority notification that can't be swiped away, so the system is less likely to close AppTamer.", "แจ้งเตือนสำคัญสูงที่ปัดทิ้งไม่ได้ เพื่อให้ระบบปิด AppTamer ยากขึ้น", "उच्च-प्राथमिकता नोटिफ़िकेशन जो हटाया नहीं जा सकता, ताकि सिस्टम AppTamer को कम बंद करे", "Notifikasi prioritas tinggi yang tidak bisa digeser agar sistem lebih sulit menutup AppTamer", "إشعار عالي الأهمية لا يمكن إزالته بالتمرير ليصعب على النظام إغلاق AppTamer", "Thông báo ưu tiên cao không thể vuốt bỏ để hệ thống khó tắt AppTamer", "উচ্চ-অগ্রাধিকার নোটিফিকেশন যা সরানো যায় না, যাতে সিস্টেম AppTamer কম বন্ধ করে"),
    "wd_run" to s("Watchdog feature is running", "ฟีเจอร์หมาเฝ้าบ้านกำลังทำงาน", "वॉचडॉग फ़ीचर चल रहा है", "Fitur Anjing Penjaga sedang berjalan", "ميزة الحارس تعمل", "Tính năng Chó giữ nhà đang chạy", "ওয়াচডগ ফিচার চলছে"),
    "wd_stop" to s("Stop", "หยุด", "रोकें", "Berhenti", "إيقاف", "Dừng", "বন্ধ"),
    "wd_need_t" to s("Battery must be Unrestricted", "ต้องตั้งแบตเตอรี่เป็นไม่จำกัดก่อน", "बैटरी अप्रतिबंधित होनी चाहिए", "Baterai harus Tanpa batasan", "يجب ضبط البطارية على بدون قيود", "Pin phải ở chế độ Không hạn chế", "ব্যাটারি সীমাহীন হতে হবে"),
    "wd_need_b" to s("Open App info, go to Battery, and choose Unrestricted. Then turn this switch on again.", "เปิดข้อมูลแอป ไปที่แบตเตอรี่ แล้วเลือก ไม่จำกัด จากนั้นเปิดสวิตช์นี้อีกครั้ง", "ऐप जानकारी खोलें, बैटरी में जाएं और अप्रतिबंधित चुनें। फिर यह स्विच दोबारा चालू करें।", "Buka Info aplikasi, masuk ke Baterai, pilih Tanpa batasan. Lalu nyalakan lagi saklar ini.", "افتح معلومات التطبيق ثم البطارية واختر بدون قيود. ثم شغّل هذا المفتاح مجددًا.", "Mở Thông tin ứng dụng, vào Pin và chọn Không hạn chế. Sau đó bật lại công tắc này.", "অ্যাপ তথ্য খুলুন, ব্যাটারিতে গিয়ে সীমাহীন বাছুন। তারপর এই সুইচ আবার চালু করুন।"),
    "wd_open" to s("Open App info", "เปิดข้อมูลแอป", "ऐप जानकारी खोलें", "Buka Info aplikasi", "افتح معلومات التطبيق", "Mở Thông tin ứng dụng", "অ্যাপের তথ্য খুলুন"),
    "wd_off_batt" to s("Watchdog stopped: battery is no longer Unrestricted", "หมาเฝ้าบ้านหยุดแล้ว: แบตเตอรี่ไม่ได้เป็นไม่จำกัดอีกต่อไป", "वॉचडॉग बंद: बैटरी अब अप्रतिबंधित नहीं है", "Anjing Penjaga berhenti: baterai tidak lagi Tanpa batasan", "توقف الحارس: لم تعد البطارية بدون قيود", "Chó giữ nhà dừng: pin không còn Không hạn chế", "ওয়াচডগ বন্ধ: ব্যাটারি আর সীমাহীন নয়"),
    "wd_chan_off" to s("Watchdog notification channel is turned off in system settings", "ช่องแจ้งเตือนหมาเฝ้าบ้านถูกปิดในการตั้งค่าระบบ", "वॉचडॉग नोटिफ़िकेशन चैनल सिस्टम सेटिंग में बंद है", "Kanal notifikasi Anjing Penjaga dimatikan di pengaturan sistem", "قناة إشعارات الحارس معطّلة في إعدادات النظام", "Kênh thông báo Chó giữ nhà bị tắt trong cài đặt hệ thống", "ওয়াচডগ নোটিফিকেশন চ্যানেল সিস্টেম সেটিংসে বন্ধ"),
    "sec_tools" to s("Tools", "เครื่องมือ", "टूल्स", "Alat", "أدوات", "Công cụ", "টুলস"),
    "selfstop" to s("Auto-close AppTamer", "ปิด AppTamer อัตโนมัติ", "AppTamer अपने-आप बंद", "Tutup AppTamer otomatis", "إغلاق AppTamer تلقائيًا", "Tự đóng AppTamer", "AppTamer নিজে বন্ধ"),
    "selfstop_d" to s("Force stops AppTamer (and Watchdog) this many minutes after the screen turns off. Opening the app turns everything back on.", "บังคับหยุด AppTamer (และหมาเฝ้าบ้าน) หลังปิดหน้าจอตามเวลาที่ตั้ง เปิดแอปอีกครั้งจะเปิดทุกอย่างคืนให้เอง", "स्क्रीन बंद होने के इतने मिनट बाद AppTamer (और वॉचडॉग) को फ़ोर्स स्टॉप करता है। ऐप खोलने पर सब वापस चालू हो जाता है।", "Paksa hentikan AppTamer (dan Anjing Penjaga) sekian menit setelah layar mati. Membuka aplikasi menyalakan semuanya kembali.", "يوقف AppTamer (والحارس) إجباريًا بعد هذه المدة من إطفاء الشاشة. فتح التطبيق يعيد تشغيل كل شيء.", "Buộc dừng AppTamer (và Chó giữ nhà) sau số phút này kể từ khi tắt màn hình. Mở ứng dụng sẽ bật lại mọi thứ.", "স্ক্রিন বন্ধ হওয়ার এত মিনিট পরে AppTamer (ও ওয়াচডগ) ফোর্স স্টপ করে। অ্যাপ খুললে সব আবার চালু হয়।"),
    "killall" to s("Auto kill background apps", "ฆ่าแอปพื้นหลังอัตโนมัติ", "बैकग्राउंड ऐप्स अपने-आप बंद", "Matikan aplikasi latar belakang otomatis", "إنهاء تطبيقات الخلفية تلقائيًا", "Tự tắt ứng dụng nền", "ব্যাকগ্রাউন্ড অ্যাপ নিজে বন্ধ"),
    "killall_d" to s("Runs am kill-all repeatedly at the interval you choose. Affects cached processes of all apps.", "สั่ง am kill-all วนซ้ำตามเวลาที่เลือก กระทบโปรเซสแคชของทุกแอป", "चुने गए अंतराल पर am kill-all बार-बार चलाता है। सभी ऐप्स की कैश प्रोसेस प्रभावित होती हैं।", "Menjalankan am kill-all berulang sesuai interval. Memengaruhi proses cache semua aplikasi.", "ينفّذ am kill-all بشكل متكرر حسب المدة المختارة. يؤثر على عمليات الذاكرة المؤقتة لكل التطبيقات.", "Chạy am kill-all lặp lại theo khoảng thời gian đã chọn. Ảnh hưởng tiến trình nền của mọi ứng dụng.", "নির্বাচিত বিরতিতে বারবার am kill-all চালায়। সব অ্যাপের ক্যাশ প্রসেসে প্রভাব পড়ে।"),
    "killall_warn" to s("Short intervals make apps restart again and again and can use more battery.", "ตั้งสั้นเกินไปทำให้แอปเปิดใหม่ซ้ำๆ และกินแบตมากขึ้น", "बहुत कम अंतराल से ऐप बार-बार शुरू होते हैं और बैटरी ज़्यादा खर्च होती है।", "Interval terlalu pendek membuat aplikasi terus restart dan boros baterai.", "الفواصل القصيرة تجعل التطبيقات تُعاد تشغيلها مرارًا وتستهلك بطارية أكثر.", "Khoảng ngắn khiến ứng dụng khởi động lại liên tục và tốn pin hơn.", "খুব কম বিরতিতে অ্যাপ বারবার চালু হয়, ব্যাটারি বেশি খরচ হয়।"),
    "relentless" to s("Unlimited rounds mode", "โหมดไม่จำกัดรอบ", "असीमित राउंड मोड", "Mode tanpa batas putaran", "وضع الجولات غير المحدودة", "Chế độ không giới hạn lượt", "সীমাহীন রাউন্ড মোড"),
    "relentless_d" to s("For the 3 most RAM-hungry managed apps: no 2-try limit. A 4th wake-up means instant force stop. After 10 rounds in total it writes a report and switches off to protect the battery.", "สำหรับ 3 แอปที่กิน RAM สูงสุดในรายการ: ไม่จำกัด 2 ครั้ง ตื่นครั้งที่ 4 บังคับหยุดทันที ครบ 10 รอบรวมจะเขียนรายงานและปิดสวิตช์เพื่อกันแบตไหล", "सूची के 3 सबसे ज़्यादा RAM वाले ऐप: 2 बार की सीमा नहीं। 4थी बार जागने पर तुरंत फ़ोर्स स्टॉप। कुल 10 राउंड के बाद रिपोर्ट लिखकर बैटरी बचाने के लिए स्विच बंद।", "Untuk 3 aplikasi paling boros RAM: tanpa batas 2 kali. Bangun ke-4 langsung dipaksa berhenti. Setelah total 10 putaran, laporan ditulis dan saklar mati demi baterai.", "لأكثر 3 تطبيقات استهلاكًا للذاكرة: بلا حد المحاولتين. الاستيقاظ الرابع يعني إيقافًا إجباريًا فوريًا. بعد 10 جولات إجمالًا يُكتب تقرير ويُطفأ المفتاح لحماية البطارية.", "Với 3 ứng dụng ngốn RAM nhất: không giới hạn 2 lần. Lần thức dậy thứ 4 bị buộc dừng ngay. Sau tổng 10 lượt sẽ ghi báo cáo và tắt công tắc để bảo vệ pin.", "সবচেয়ে বেশি RAM খাওয়া ৩টি অ্যাপের জন্য: ২ বারের সীমা নেই। ৪র্থ বার জাগলে সঙ্গে সঙ্গে ফোর্স স্টপ। মোট ১০ রাউন্ডের পর রিপোর্ট লিখে ব্যাটারি বাঁচাতে সুইচ বন্ধ।"),
    "lg_selfstop" to s("AppTamer closed itself (idle timer)", "AppTamer ปิดตัวเองแล้ว (ตัวจับเวลา)", "AppTamer ने खुद को बंद किया (टाइमर)", "AppTamer menutup diri (timer)", "أغلق AppTamer نفسه (المؤقت)", "AppTamer tự đóng (hẹn giờ)", "AppTamer নিজেকে বন্ধ করেছে (টাইমার)"),
    "lg_killall" to s("Killed background processes (every %s)", "ฆ่าแอปพื้นหลังแล้ว (ทุก %s)", "बैकग्राउंड प्रोसेस बंद (हर %s)", "Proses latar belakang dimatikan (setiap %s)", "تم إنهاء عمليات الخلفية (كل %s)", "Đã tắt tiến trình nền (mỗi %s)", "ব্যাকগ্রাউন্ড প্রসেস বন্ধ (প্রতি %s)"),
    "lg_relwake" to s("Woke up again (this app %s, total %s)", "ตื่นขึ้นมาอีก (แอปนี้ %s ครั้ง รวม %s)", "फिर जागा (यह ऐप %s, कुल %s)", "Bangun lagi (aplikasi ini %s, total %s)", "استيقظ مجددًا (هذا التطبيق %s، الإجمالي %s)", "Thức dậy lại (ứng dụng này %s, tổng %s)", "আবার জেগেছে (এই অ্যাপ %s, মোট %s)"),
    "lg_relstop" to s("Woke 4+ times, force stopped immediately", "ตื่นครบ 4 ครั้ง บังคับหยุดทันที", "4+ बार जागा, तुरंत फ़ोर्स स्टॉप", "Bangun 4+ kali, langsung dipaksa berhenti", "استيقظ 4 مرات أو أكثر، إيقاف إجباري فوري", "Thức 4+ lần, buộc dừng ngay", "৪+ বার জেগেছে, সঙ্গে সঙ্গে ফোর্স স্টপ"),
    "lg_relreport" to s("Unlimited mode stopped after %s rounds: %s", "โหมดไม่จำกัดรอบหยุดหลัง %s รอบ: %s", "असीमित मोड %s राउंड बाद बंद: %s", "Mode tanpa batas berhenti setelah %s putaran: %s", "توقف الوضع غير المحدود بعد %s جولات: %s", "Chế độ không giới hạn dừng sau %s lượt: %s", "সীমাহীন মোড %s রাউন্ড পর বন্ধ: %s"),
    "notif_rel" to s("Unlimited mode stopped after 10 rounds — see Logs", "โหมดไม่จำกัดรอบหยุดหลัง 10 รอบ ดูที่ประวัติ", "असीमित मोड 10 राउंड बाद बंद — लॉग देखें", "Mode tanpa batas berhenti setelah 10 putaran — lihat Log", "توقف الوضع غير المحدود بعد 10 جولات — راجع السجلات", "Chế độ không giới hạn dừng sau 10 lượt — xem Nhật ký", "সীমাহীন মোড ১০ রাউন্ড পর বন্ধ — লগ দেখুন"),
    "theme" to s("Theme", "ธีม", "थीम", "Tema", "المظهر", "Giao diện", "থিম"),
    "th_sys" to s("Follow system", "ตามระบบ", "सिस्टम के अनुसार", "Ikuti sistem", "حسب النظام", "Theo hệ thống", "সিস্টেম অনুযায়ী"),
    "th_light" to s("Light", "สว่าง (ขาว)", "हल्का", "Terang", "فاتح", "Sáng", "হালকা"),
    "th_dark" to s("Dark", "มืด (ดำ)", "गहरा", "Gelap", "داكن", "Tối", "গাঢ়")
)

private val STR: Map<String, List<String>> = STR_A + STR_B + STR_C

fun tr(l: Lang, key: String, vararg a: Any): String {
    val row = STR[key] ?: return key
    val raw = row.getOrNull(l.ordinal)?.takeIf { it.isNotEmpty() } ?: row[0]
    return if (a.isEmpty()) raw else try { String.format(Locale.ENGLISH, raw, *a) } catch (_: Exception) { raw }
}

val LocalLang = compositionLocalOf { Lang.EN }

@Composable
fun t(key: String, vararg a: Any): String = tr(LocalLang.current, key, *a)

fun argLoc(l: Lang, s: String): String =
    Mode.values().firstOrNull { it.name == s }?.let { tr(l, it.key) } ?: when (s) {
        "STOP" -> tr(l, "a_stop")
        "SLEEP" -> tr(l, "a_sleep")
        else -> s
    }

// ============================================================ Storage

object Store {
    private lateinit var sp: SharedPreferences
    fun init(c: Context) { sp = c.getSharedPreferences("apptamer", Context.MODE_PRIVATE) }

    fun loadPrefs(): Prefs = sp.getString("prefs", null)
        ?.let { runCatching { prefsFrom(JSONObject(it)) }.getOrNull() } ?: Prefs()
    fun savePrefs(p: Prefs) = sp.edit().putString("prefs", p.toJson().toString()).apply()
    fun savePrefsNow(p: Prefs) = sp.edit().putString("prefs", p.toJson().toString()).commit()

    fun loadApps(): List<ManagedApp> = sp.getString("apps", null)
        ?.let { runCatching { JSONArray(it).objs().map { o -> ManagedApp.fromJson(o) } }.getOrNull() } ?: emptyList()
    fun saveApps(l: List<ManagedApp>) = sp.edit().putString("apps", JSONArray(l.map { it.toJson() }).toString()).apply()

    fun loadLogs(): List<LogEntry> = sp.getString("logs", null)
        ?.let { runCatching { JSONArray(it).objs().map { o -> LogEntry.fromJson(o) } }.getOrNull() } ?: emptyList()
    fun saveLogs(l: List<LogEntry>) = sp.edit().putString("logs", JSONArray(l.map { it.toJson() }).toString()).apply()

    fun loadExtreme(): Set<String> = sp.getStringSet("extreme", emptySet())!!.toSet()
    fun saveExtreme(v: Set<String>) = sp.edit().putStringSet("extreme", v).apply()

    fun loadProfiles(): List<Profile> = sp.getString("profiles", null)
        ?.let { runCatching { JSONArray(it).objs().map { o -> Profile.fromJson(o) } }.getOrNull() } ?: emptyList()
    fun saveProfiles(l: List<Profile>) = sp.edit().putString("profiles", JSONArray(l.map { it.toJson() }).toString()).apply()
}

// ============================================================ Shizuku shell

data class Res(val code: Int, val out: String)

object Sh {
    // Shizuku.newProcess is private since API 13.1 -> call by reflection
    private val newProc by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
        ).apply { isAccessible = true }
    }
    private val safe = Regex("^[A-Za-z0-9._]+$")
    fun ok(pkg: String) = safe.matches(pkg)

    suspend fun run(cmd: String): Res = withContext(Dispatchers.IO) {
        try {
            val p = newProc.invoke(null, arrayOf("sh", "-c", "($cmd) 2>&1"), null, null) as Process
            val killer = launch { delay(20_000L); runCatching { p.destroy() } }
            try {
                val out = p.inputStream.bufferedReader().use { it.readText() }
                Res(p.waitFor(), out.trim())
            } finally { killer.cancel() }
        } catch (t: Throwable) {
            Res(-1, t.cause?.message ?: t.message ?: "error")
        }
    }
}

// ============================================================ Notifications

object Notifier {
    const val CH_SVC = "svc"
    const val CH_ALERT = "alert"
    const val ID_SVC = 1
    const val ID_SHZ = 2
    const val CH_GUARD = "guard"
    const val CH_NEW = "newapp"
    const val ACT_YES = "com.AppTamer.optimizer.YES"
    const val ACT_NO = "com.AppTamer.optimizer.NO"
    const val ACT_WD_STOP = "com.AppTamer.optimizer.WD_STOP"
    const val ACT_REPOST = "com.AppTamer.optimizer.REPOST"
    const val ACT_SELFSTOP = "com.AppTamer.optimizer.SELFSTOP"

    fun channels(c: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_SVC, "AppTamer", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Alerts", NotificationManager.IMPORTANCE_HIGH))
            nm.createNotificationChannel(NotificationChannel(CH_GUARD, "Watchdog", NotificationManager.IMPORTANCE_HIGH))
            nm.createNotificationChannel(NotificationChannel(CH_NEW, "New apps", NotificationManager.IMPORTANCE_HIGH))
        }
    }

    fun service(c: Context, text: String): Notification {
        val l = Engine.lang
        val pi = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        if (!Engine.prefs.value.watchdog) {
            return NotificationCompat.Builder(c, CH_SVC)
                .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
                .setContentTitle(tr(l, "notif_title"))
                .setContentText(text).setOngoing(true).setContentIntent(pi).build()
        }
        // Watchdog: high-importance, ongoing, red circle icon, has a Stop button
        val stop = PendingIntent.getBroadcast(c, 1, Intent(c, ActionReceiver::class.java).setAction(ACT_WD_STOP), PendingIntent.FLAG_IMMUTABLE)
        val del = PendingIntent.getBroadcast(c, 2, Intent(c, ActionReceiver::class.java).setAction(ACT_REPOST), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(c, CH_GUARD)
            .setSmallIcon(R.drawable.ic_guard).setColor(0xFFE53935.toInt())
            .setContentTitle(tr(l, "wd_run")).setContentText(text)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pi).setDeleteIntent(del)   // swiped away (Android 14+) -> re-post
            .addAction(0, tr(l, "wd_stop"), stop).build()
    }

    fun newApp(c: Context, pkg: String, label: String, icon: android.graphics.Bitmap?) {
        val l = Engine.lang
        val nid = 1000 + (pkg.hashCode() and 0xFFFF)
        val fl = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        fun act(a: String, rc: Int) = PendingIntent.getBroadcast(
            c, nid * 4 + rc,
            Intent(c, ActionReceiver::class.java).setAction(a).putExtra("pkg", pkg).putExtra("nid", nid)
                .setData(Uri.parse("apptamer://new/$pkg/$a")), fl
        )
        val open = PendingIntent.getActivity(
            c, nid * 4 + 3,
            Intent(c, MainActivity::class.java).putExtra("add_pkg", pkg).setData(Uri.parse("apptamer://add/$pkg"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), fl
        )
        val n = NotificationCompat.Builder(c, CH_NEW)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setLargeIcon(icon)
            .setContentTitle(label)
            .setContentText(tr(l, "new_q"))
            .setStyle(NotificationCompat.BigTextStyle().bigText(tr(l, "new_q")))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .addAction(0, tr(l, "yes"), act(ACT_YES, 0))
            .addAction(0, tr(l, "no"), act(ACT_NO, 1))
            .addAction(0, tr(l, "add_ctl"), open)
            .build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(nid, n) }
    }

    fun alert(c: Context, id: Int, text: String) {
        val pi = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(c, CH_ALERT)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("AppTamer").setContentText(text)
            .setAutoCancel(true).setContentIntent(pi).build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(id, n) }
    }

    fun cancel(c: Context, id: Int) {
        runCatching { c.getSystemService(NotificationManager::class.java).cancel(id) }
    }
}

// ============================================================ Engine

object Engine {
    lateinit var app: Context
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val prefs = MutableStateFlow(Prefs())
    val apps = MutableStateFlow<List<ManagedApp>>(emptyList())
    val logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val profiles = MutableStateFlow<List<Profile>>(emptyList())
    val shz = MutableStateFlow(ShzState.OFF)
    val fgPkg = MutableStateFlow<String?>(null)
    val pendingAdd = MutableStateFlow<String?>(null)
    @Volatile var serviceUp = false
    var repostHook: (() -> Unit)? = null
    val lang: Lang get() = prefs.value.lang

    private val mutex = Mutex()
    private var loopJob: Job? = null
    private var lastRam = 0L
    private var lastEsc = 0L
    private var dynCache: Set<String> = emptySet()
    private var dynAt = 0L
    private var playCache: Set<String> = emptySet()
    private var playAt = 0L
    private val power get() = app.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val hardPkgs = setOf(
        "android", "com.android.systemui", "com.android.phone", "com.android.server.telecom",
        "com.android.settings", "com.android.webview", "com.google.android.webview", "com.google.android.trichromelibrary",
        "com.android.bluetooth", "com.android.nfc", "com.android.shell",
        "com.android.inputmethod.latin", "moe.shizuku.privileged.api",
        "com.google.android.deskclock", "com.android.deskclock", "com.sec.android.app.clockpackage",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.android.emergency", "com.android.cellbroadcastreceiver"
    )
    private val hardPrefixes = listOf(
        "com.android.providers.", "com.google.android.gms", "com.google.android.gsf", "com.android.server."
    )

    fun init(c: Context) {
        app = c.applicationContext
        prefs.value = Store.loadPrefs()
        apps.value = Store.loadApps()
        logs.value = Store.loadLogs()
        profiles.value = Store.loadProfiles()
        try {
            Shizuku.addBinderReceivedListenerSticky { refreshShizuku(); ensureService() }
            Shizuku.addBinderDeadListener { refreshShizuku() }
            Shizuku.addRequestPermissionResultListener { _, _ -> refreshShizuku() }
        } catch (_: Throwable) {}
        refreshShizuku()
    }

    // ---------------------------------------------------- state helpers
    fun setPrefs(f: (Prefs) -> Prefs) { prefs.update(f); Store.savePrefs(prefs.value) }
    private fun saveApps() = Store.saveApps(apps.value)

    private fun updateApp(pkg: String, persist: Boolean = false, f: (ManagedApp) -> ManagedApp) {
        apps.update { l -> l.map { if (it.pkg == pkg) f(it) else it } }
        if (persist) saveApps()
    }

    fun log(pkg: String, label: String, kind: String, ok: Boolean = true,
            a: String = "", b: String = "", c: String = "", ram: Int = 0) {
        logs.update { listOf(LogEntry(System.currentTimeMillis(), pkg, label, kind, ok, a, b, c, ram)) + it.take(399) }
        Store.saveLogs(logs.value)
    }

    fun refreshShizuku() {
        val st = try {
            if (!Shizuku.pingBinder()) ShzState.OFF
            else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) ShzState.READY
            else ShzState.NO_PERM
        } catch (_: Throwable) { ShzState.OFF }
        val old = shz.value
        if (st == old) return
        shz.value = st
        if (st == ShzState.READY) {
            Notifier.cancel(app, Notifier.ID_SHZ)
            log("", "", "shz_up")
        } else if (old == ShzState.READY) {
            log("", "", "shz_down", false)
            if (prefs.value.monitoring) Notifier.alert(app, Notifier.ID_SHZ, tr(lang, "notif_shz"))
        }
    }

    // ---------------------------------------------------- protection rules
    private fun dynamicProtected(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - dynAt < 300_000L && dynCache.isNotEmpty()) return dynCache
        val s = mutableSetOf<String>()
        runCatching {
            app.packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName?.let { s.add(it) }
        }
        runCatching {
            android.provider.Settings.Secure.getString(app.contentResolver, "default_input_method")
                ?.substringBefore('/')?.let { s.add(it) }
        }
        runCatching { (app.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)?.defaultDialerPackage?.let { s.add(it) } }
        runCatching { Telephony.Sms.getDefaultSmsPackage(app)?.let { s.add(it) } }
        dynCache = s; dynAt = now
        return s
    }

    fun isHardProtected(pkg: String) =
        pkg == app.packageName || pkg in hardPkgs || hardPrefixes.any { pkg.startsWith(it) } || pkg in dynamicProtected()

    fun isProtected(pkg: String) = isHardProtected(pkg) || pkg in prefs.value.userProtected

    // ---------------------------------------------------- environment probes
    private suspend fun foregroundPkg(): String? {
        val o = Sh.run("dumpsys activity activities | grep -E 'ResumedActivity'").out
        Regex("""ActivityRecord\{\S+ u\d+ ([\w.]+)/""").find(o)?.groupValues?.get(1)?.let { return it }
        // fallback for ROMs / Android versions with a different dump format
        val w = Sh.run("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'").out
        return Regex("""u\d+ ([\w.]+)/""").find(w)?.groupValues?.get(1)
    }

    private suspend fun isCallActive(): Boolean {
        val o = Sh.run("dumpsys telephony.registry | grep -E 'mCallState'").out
        return Regex("""mCallState=(\d)""").findAll(o).any { it.groupValues[1] != "0" }
    }

    private suspend fun playingPkgs(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - playAt < 10_000L) return playCache
        val out = Sh.run("dumpsys media_session | grep -E 'package=|state=PlaybackState'").out
        var cur = ""
        val res = mutableSetOf<String>()
        for (line in out.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("package=")) cur = l.removePrefix("package=").trim()
            else if (l.contains("PlaybackState {state=3") && cur.isNotEmpty()) res += cur
        }
        playCache = res; playAt = now
        return res
    }

    private suspend fun isNavigating(pkg: String): Boolean {
        val o = Sh.run("dumpsys activity services $pkg").out
        if (!o.contains("isForeground=true")) return false
        return Regex("""(?:foregroundServiceType|types)=0x([0-9a-fA-F]+)""").findAll(o)
            .any { ((it.groupValues[1].toLongOrNull(16) ?: 0L) and 8L) != 0L }
    }

    private suspend fun exempt(pkg: String): Boolean {
        if (!prefs.value.protectActive) return false
        return pkg in playingPkgs() || isNavigating(pkg)
    }

    private suspend fun readPssMb(pkg: String): Int {
        val o = Sh.run("dumpsys meminfo $pkg | grep -E 'TOTAL'").out
        val kb = Regex("""TOTAL PSS:\s+(\d+)""").find(o)?.groupValues?.get(1)?.toLongOrNull()
            ?: Regex("""(?m)^\s*TOTAL\s+(\d+)""").find(o)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return (kb / 1024).toInt()
    }

    private suspend fun isAlive(pkg: String): Boolean {
        val o = Sh.run("ps -A -o NAME | grep -F $pkg").out
        return o.lineSequence().any { val l = it.trim(); l == pkg || l.startsWith("$pkg:") }
    }

    private suspend fun isEscaped(a: ManagedApp, mode: Mode): Boolean =
        if ((a.appliedMode ?: mode) == Mode.GENTLE && !(prefs.value.relentless && a.wakes >= REL_FORCE_AT)) {
            val o = Sh.run("am get-standby-bucket ${a.pkg}").out
            val n = Regex("""\d+""").find(o)?.value?.toIntOrNull()
            n != null && n < 40
        } else isAlive(a.pkg)

    private fun battery(): Pair<Int, Boolean> {
        val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val sc = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        return (if (lvl >= 0) lvl * 100 / sc else 100) to charging
    }

    fun effectiveMode(a: ManagedApp): Mode {
        val p = prefs.value
        if (p.schedOn && p.schedStart != p.schedEnd) {
            val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            val inside = if (p.schedStart < p.schedEnd) h in p.schedStart until p.schedEnd else (h >= p.schedStart || h < p.schedEnd)
            if (inside) return Mode.EXTREME
        }
        if (p.battOn) {
            val (lvl, charging) = battery()
            if (lvl <= p.battPct && !charging) return Mode.EXTREME
        }
        return a.mode
    }

    // ---------------------------------------------------- actions
    private suspend fun applyMode(a: ManagedApp, mode: Mode, screenOff: Boolean): Boolean {
        val p = a.pkg
        if (!Sh.ok(p)) return false
        val cmds = when (mode) {
            Mode.GENTLE -> listOf("am set-standby-bucket $p restricted")
            Mode.BALANCED -> listOf(
                "am set-standby-bucket $p restricted",
                if (screenOff) "am force-stop $p" else "am kill $p"
            )
            Mode.EXTREME -> listOf(
                "cmd appops set $p RUN_ANY_IN_BACKGROUND ignore",
                "cmd appops set $p RUN_IN_BACKGROUND ignore",
                "am force-stop $p"
            )
        }
        var ok = true
        if (mode == Mode.EXTREME) Store.saveExtreme(Store.loadExtreme() + p)   // remember, so it can be undone
        Sh.run("cmd activity set-inactive $p true")   // backup command for all 3 modes
        for (c in cmds) {
            val r = Sh.run(c)
            if (r.code != 0 || r.out.contains("Exception") || r.out.contains("Error")) {
                ok = false
                log(p, a.label, "fail", false, r.out.take(80).ifEmpty { "exit ${r.code}" })
            }
        }
        return ok
    }

    private suspend fun doTame(a: ManagedApp, mode: Mode, screenOff: Boolean) {
        val pss = if (mode != Mode.GENTLE) readPssMb(a.pkg) else 0
        val ok = applyMode(a, mode, screenOff)
        val now = System.currentTimeMillis()
        updateApp(a.pkg) { it.copy(tamed = true, tamedAt = now, appliedMode = mode, ramMb = 0, peakRam = maxOf(it.peakRam, pss)) }
        log(a.pkg, a.label, if (screenOff) "screen" else "tame", ok, mode.name, ram = pss)
    }

    private suspend fun restoreApp(pkg: String) {
        if (!Sh.ok(pkg)) return
        Sh.run("cmd activity set-inactive $pkg false")
        Sh.run("cmd appops set $pkg RUN_ANY_IN_BACKGROUND default")
        Sh.run("cmd appops set $pkg RUN_IN_BACKGROUND default")
        Sh.run("am set-standby-bucket $pkg active")
        Store.saveExtreme(Store.loadExtreme() - pkg)
    }

    private suspend fun giveUp(a: ManagedApp) {
        restoreApp(a.pkg)
        updateApp(a.pkg, true) { it.copy(unmanageable = true, tamed = false, bgSince = 0L, appliedMode = null) }
        log(a.pkg, a.label, "giveup", false)
        Notifier.alert(app, 100 + (a.pkg.hashCode() and 0xFFF), tr(lang, "notif_giveup", a.label))
    }

    // App woke up again: restart its countdown from 0; after MAX_ESCAPES give up.
    private suspend fun handleEscape(a: ManagedApp) {
        Advanced.onWake(a.pkg)
        if (prefs.value.relentless && a.pkg in relGroup()) { handleRelentless(a); return }
        val n = a.escapes + 1
        if (n > MAX_ESCAPES) { giveUp(a); return }
        val now = System.currentTimeMillis()
        updateApp(a.pkg, true) { it.copy(escapes = n, tamed = false, bgSince = now, tamedAt = 0L, appliedMode = null) }
        log(a.pkg, a.label, "escape", false, n.toString(), MAX_ESCAPES.toString())
    }

    private suspend fun psSet(): Set<String> =
        Sh.run("ps -A -o NAME").out.lineSequence().map { it.trim().substringBefore(':') }.filter { it.isNotEmpty() }.toSet()

    // ---------------------------------------------------- main loop
    fun startLoop() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            while (isActive) {
                try {
                    withWake { tick(); killAllCheck() }
                    watchdogCheck()
                } catch (e: CancellationException) { throw e } catch (_: Throwable) {}
                delay(15_000L)
            }
        }
    }

    fun stopLoop() { loopJob?.cancel(); loopJob = null }

    fun refreshNow() { scope.launch { runCatching { tick(true) } } }

    private suspend fun tick(force: Boolean = false) = mutex.withLock {
        refreshShizuku()
        if (shz.value != ShzState.READY || apps.value.isEmpty()) return@withLock
        if (isCallActive()) return@withLock
        val now = System.currentTimeMillis()
        val interactive = power.isInteractive
        val fg = if (interactive) foregroundPkg() else null
        fgPkg.value = fg
        val procs = psSet()
        val ramDue = force || now - lastRam >= prefs.value.ramIntervalSec * 1000L
        if (ramDue) lastRam = now
        val escDue = force || now - lastEsc >= 60_000L
        if (escDue) lastEsc = now

        for (a0 in apps.value) {
            val a1 = apps.value.firstOrNull { it.pkg == a0.pkg } ?: continue
            val alive = a1.pkg in procs
            if (alive != a1.alive) updateApp(a1.pkg) { it.copy(alive = alive) }
            val a = a1.copy(alive = alive)
            if (!isAvailable(a.pkg)) continue   // frozen / hidden / removed: leave it alone
            if (a.unmanageable) continue
            if (a.syncUntil > now) continue
            if (a.syncUntil != 0L) {
                updateApp(a.pkg, true) { it.copy(syncUntil = 0L, bgSince = now) }
                log(a.pkg, a.label, "sync_end")
                continue
            }
            if (isProtected(a.pkg)) continue
            // Extreme was only temporary (schedule / battery rule) or the mode changed: lift it, even after a restart
            if (a.pkg in Store.loadExtreme() && effectiveMode(a) != Mode.EXTREME) restoreApp(a.pkg)

            var ram = a.ramMb
            if (force || ramDue) {
                ram = readPssMb(a.pkg)
                if (ram != a.ramMb || ram > a.peakRam) updateApp(a.pkg) { it.copy(ramMb = ram, peakRam = maxOf(it.peakRam, ram)) }
            }

            // app the user is using right now: never touch, reset its timers
            if (interactive && a.pkg == fg) {
                if (a.tamed || a.bgSince != 0L) updateApp(a.pkg) { it.copy(tamed = false, bgSince = 0L, tamedAt = 0L, appliedMode = null) }
                continue
            }

            val mode = effectiveMode(a)
            var cur = a
            if (cur.bgSince == 0L) {
                cur = cur.copy(bgSince = now)
                updateApp(a.pkg) { it.copy(bgSince = now) }
            }

            // mode changed (schedule / battery rule): release old Extreme restrictions
            if (cur.tamed && cur.appliedMode != null && cur.appliedMode != mode) {
                if (cur.appliedMode == Mode.EXTREME) restoreApp(cur.pkg)
                updateApp(cur.pkg) { it.copy(tamed = false, bgSince = now, appliedMode = null) }
                continue
            }

            // RAM limit
            if (ramDue && cur.ramLimitMb > 0 && ram > cur.ramLimitMb &&
                !(mode == Mode.GENTLE && cur.tamed) && !exempt(cur.pkg)) {
                if (cur.tamed) { handleEscape(cur); continue }
                val sleepOnly = mode == Mode.GENTLE
                Sh.run("cmd activity set-inactive ${cur.pkg} true")
                val r = Sh.run(if (sleepOnly) "am set-standby-bucket ${cur.pkg} restricted" else "am force-stop ${cur.pkg}")
                updateApp(cur.pkg) { it.copy(tamed = true, tamedAt = System.currentTimeMillis(), appliedMode = mode, ramMb = if (sleepOnly) it.ramMb else 0) }
                log(cur.pkg, cur.label, "ram", r.code == 0, ram.toString(), cur.ramLimitMb.toString(),
                    if (sleepOnly) "SLEEP" else "STOP", if (sleepOnly) 0 else ram)
                continue
            }

            if (!cur.tamed) {
                if (now - cur.bgSince >= cur.timerMin * 60_000L && !exempt(cur.pkg)) doTame(cur, mode, false)
            } else if (escDue && now - cur.tamedAt > 60_000L) {
                if (isEscaped(cur, mode)) handleEscape(cur)
                else if (cur.escapes > 0 && now - cur.tamedAt > 30 * 60_000L) updateApp(cur.pkg, true) { it.copy(escapes = 0) }
            }
        }
    }

    /** Called by GuardService when the screen turns off. */
    fun onScreenOff() {
        scheduleSelfStop()
        scope.launch {
            withWake {
                delay(3000)
                if (power.isInteractive) return@withWake
                mutex.withLock {
                    if (shz.value != ShzState.READY || isCallActive()) return@withLock
                    val now = System.currentTimeMillis()
                    for (a0 in apps.value) {
                        val a = apps.value.firstOrNull { it.pkg == a0.pkg } ?: continue
                        if (a.unmanageable || a.syncUntil > now || isProtected(a.pkg) || !isAvailable(a.pkg)) continue
                        val mode = effectiveMode(a)
                        if (mode == Mode.GENTLE || exempt(a.pkg)) continue
                        doTame(a, mode, true)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------- stability helpers
    /** Keeps the CPU awake (max 60 s) while we work, so screen-off handling is not cut by doze. */
    private suspend fun <T> withWake(block: suspend () -> T): T {
        val wl = runCatching {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AppTamer:work").apply { setReferenceCounted(false); acquire(60_000L) }
        }.getOrNull()
        try { return block() } finally { runCatching { if (wl?.isHeld == true) wl.release() } }
    }

    fun loopActive() = loopJob?.isActive == true

    // ---------------------------------------------------- auto kill-all loop
    private var lastKillAll = 0L
    private var killRuns = 0L

    private suspend fun killAllCheck() {
        val p = prefs.value
        if (!p.killAllOn || shz.value != ShzState.READY) return
        val now = System.currentTimeMillis()
        if (now - lastKillAll < p.killAllMin * 60_000L) return
        if (isCallActive()) return
        lastKillAll = now
        killRuns++
        val r = Sh.run("am kill-all")
        // avoid flooding the log with short intervals
        if (r.code != 0) log("", "", "fail", false, "am kill-all: " + r.out.take(60))
        else if (p.killAllMin >= 15 || killRuns % 15 == 1L) log("", "", "killall", true, fmtMin(p.killAllMin))
    }

    // ---------------------------------------------------- unlimited-rounds mode (top 3 RAM apps)
    private var relRounds = 0

    private fun relGroup(): Set<String> = apps.value
        .filter { !it.unmanageable && it.peakRam > 0 && isAvailable(it.pkg) && !isProtected(it.pkg) }
        .sortedByDescending { it.peakRam }.take(3).map { it.pkg }.toSet()

    private suspend fun handleRelentless(a: ManagedApp) {
        relRounds++
        val w = a.wakes + 1
        val now = System.currentTimeMillis()
        log(a.pkg, a.label, "relwake", false, w.toString(), relRounds.toString())
        if (relRounds >= REL_MAX_ROUNDS) { relentlessReport(); return }
        if (w >= REL_FORCE_AT) {
            Sh.run("am force-stop ${a.pkg}")
            updateApp(a.pkg) { it.copy(wakes = w, tamed = true, tamedAt = now, appliedMode = effectiveMode(a), ramMb = 0) }
            log(a.pkg, a.label, "relstop", true)
        } else {
            updateApp(a.pkg) { it.copy(wakes = w, tamed = false, bgSince = now, tamedAt = 0L, appliedMode = null) }
        }
    }

    private fun relentlessReport() {
        val rows = apps.value.filter { it.wakes > 0 }.joinToString(", ") { "${it.label} x${it.wakes}" }
        log("", "", "relreport", false, relRounds.toString(), rows)
        Notifier.alert(app, 5, tr(lang, "notif_rel"))
        relRounds = 0
        apps.update { l -> l.map { it.copy(wakes = 0) } }
        setPrefs { it.copy(relentless = false) }
    }

    fun setRelentless(on: Boolean) {
        relRounds = 0
        apps.update { l -> l.map { it.copy(wakes = 0) } }
        if (on) refreshNow()
    }

    // ---------------------------------------------------- auto-close AppTamer
    private fun selfStopPi() = PendingIntent.getBroadcast(
        app, 77, Intent(app, ActionReceiver::class.java).setAction(Notifier.ACT_SELFSTOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** Called when the screen turns off: arm the timer. */
    fun scheduleSelfStop() {
        val p = prefs.value
        val am = app.getSystemService(AlarmManager::class.java)
        runCatching { am.cancel(selfStopPi()) }
        if (!p.selfStopOn || p.autoStopped) return
        runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + p.selfStopMin * 60_000L, selfStopPi())
        }
    }

    /** Screen came back on: cancel the timer. */
    fun cancelSelfStop() { runCatching { app.getSystemService(AlarmManager::class.java).cancel(selfStopPi()) } }

    fun selfStopNow(done: () -> Unit = {}) {
        scope.launch {
            try {
                val p = prefs.value
                if (!p.selfStopOn || power.isInteractive) return@launch
                prefs.update { it.copy(autoStopped = true, resumeWatchdog = it.watchdog, watchdog = false) }
                Store.savePrefsNow(prefs.value)
                log("", "", "selfstop")
                delay(800)
                app.guard(false)
                delay(300)
                if (shz.value == ShzState.READY) Sh.run("am force-stop ${app.packageName}")
            } finally { done() }
        }
    }

    /** User opened the app after an auto-close: turn monitoring (and Watchdog) back on. */
    fun resumeFromAutoStop() {
        if (!prefs.value.autoStopped) return
        setPrefs { it.copy(autoStopped = false, monitoring = true, watchdog = it.resumeWatchdog && app.batteryUnrestricted()) }
        app.guard(true)
    }

    /** Restart the guard service if it died (allowed when battery is Unrestricted or the app is visible). */
    fun ensureService() {
        val p = prefs.value
        if (p.accepted && p.monitoring && !p.autoStopped && !serviceUp) app.guard(true)
    }

    private fun watchdogCheck() {
        if (!prefs.value.watchdog) return
        if (!power.isIgnoringBatteryOptimizations(app.packageName)) {
            setPrefs { it.copy(watchdog = false) }
            Notifier.alert(app, 3, tr(lang, "wd_off_batt"))
            repostHook?.invoke()
            return
        }
        val nm = app.getSystemService(NotificationManager::class.java)
        val present = runCatching { nm.activeNotifications.any { it.id == Notifier.ID_SVC } }.getOrDefault(true)
        if (!present) repostHook?.invoke()
    }

    fun labelOf(pkg: String): String = runCatching {
        app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** False for apps that are frozen, suspended, hidden or uninstalled: they are not shown or managed. */
    fun isAvailable(pkg: String): Boolean = runCatching {
        val ai = app.packageManager.getApplicationInfo(pkg, 0)
        ai.enabled && (ai.flags and ApplicationInfo.FLAG_SUSPENDED) == 0
    }.getOrDefault(false)

    // ---------------------------------------------------- new app alert
    fun onNewApp(pkg: String) {
        if (!prefs.value.newAppAlert || !Sh.ok(pkg) || isProtected(pkg)) return
        if (apps.value.any { it.pkg == pkg }) return
        val pm = app.packageManager
        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return
        if ((ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0) return
        val icon = runCatching { pm.getApplicationIcon(pkg).toBitmap(128, 128) }.getOrNull()
        Notifier.newApp(app, pkg, pm.getApplicationLabel(ai).toString(), icon)
    }

    fun forceStopNow(pkg: String, done: () -> Unit = {}) {
        scope.launch {
            try {
                mutex.withLock {
                    if (shz.value != ShzState.READY) { Notifier.alert(app, 4, tr(lang, "need_shz")); return@withLock }
                    if (!Sh.ok(pkg)) return@withLock
                    val r = Sh.run("am force-stop $pkg")
                    log(pkg, labelOf(pkg), "newstop", r.code == 0)
                }
            } finally { done() }
        }
    }

    // ---------------------------------------------------- user operations
    fun configure(targets: List<ManagedApp>, mode: Mode, timer: Int, ram: Int) {
        scope.launch {
            mutex.withLock {
                for (t0 in targets) {
                    if (!Sh.ok(t0.pkg) || isHardProtected(t0.pkg)) continue
                    val ex = apps.value.firstOrNull { it.pkg == t0.pkg }
                    if (ex != null && ex.tamed && shz.value == ShzState.READY) restoreApp(ex.pkg)
                    val n = (ex ?: t0).copy(
                        mode = mode, timerMin = timer, ramLimitMb = ram, bgSince = 0L, tamed = false,
                        tamedAt = 0L, appliedMode = null, escapes = 0, unmanageable = false, ramMb = ex?.ramMb ?: 0
                    )
                    apps.update { l -> if (ex != null) l.map { if (it.pkg == n.pkg) n else it } else l + n }
                }
                saveApps()
            }
        }
    }

    fun syncApps(pkgs: Collection<String>, minutes: Int) {
        scope.launch {
            mutex.withLock {
                val until = System.currentTimeMillis() + minutes * 60_000L
                for (p in pkgs) {
                    val a = apps.value.firstOrNull { it.pkg == p } ?: continue
                    if (!Sh.ok(p)) continue
                    Sh.run("cmd activity set-inactive $p false")
                    Sh.run("cmd appops set $p RUN_ANY_IN_BACKGROUND allow")
                    Sh.run("cmd appops set $p RUN_IN_BACKGROUND allow")
                    Sh.run("am set-standby-bucket $p active")
                    updateApp(p) { it.copy(syncUntil = until, tamed = false, bgSince = 0L, tamedAt = 0L, appliedMode = null, escapes = 0, unmanageable = false) }
                    log(p, a.label, "sync", true, fmtMin(minutes))
                }
                saveApps()
            }
        }
    }

    fun remove(pkg: String) {
        scope.launch {
            mutex.withLock {
                if (shz.value == ShzState.READY) restoreApp(pkg)
                apps.update { it.filterNot { a -> a.pkg == pkg } }
                saveApps()
            }
        }
    }

    fun protect(pkg: String) {
        remove(pkg)
        setPrefs { it.copy(userProtected = it.userProtected + pkg) }
    }

    fun unprotect(pkg: String) = setPrefs { it.copy(userProtected = it.userProtected - pkg) }

    fun retry(pkg: String) = updateApp(pkg, true) {
        it.copy(unmanageable = false, escapes = 0, bgSince = 0L, tamed = false, appliedMode = null)
    }

    fun restoreAll() {
        scope.launch {
            mutex.withLock {
                refreshShizuku()
                if (shz.value != ShzState.READY) return@withLock   // cannot undo anything: keep the list
                (apps.value.map { it.pkg } + Store.loadExtreme()).distinct().forEach { restoreApp(it) }
                Advanced.resetAll()
                apps.value = emptyList()
                saveApps()
                log("", "", "restore")
            }
        }
    }

    fun clearLogs() { logs.value = emptyList(); Store.saveLogs(emptyList()) }

    // ---------------------------------------------------- profiles / backup
    fun saveProfile(name: String) {
        if (name.isBlank()) return
        val snap = apps.value.map {
            it.copy(bgSince = 0L, tamed = false, tamedAt = 0L, appliedMode = null, syncUntil = 0L, escapes = 0, unmanageable = false, ramMb = 0)
        }
        profiles.update { l -> l.filterNot { it.name == name } + Profile(name, snap) }
        Store.saveProfiles(profiles.value)
    }

    fun deleteProfile(name: String) {
        profiles.update { l -> l.filterNot { it.name == name } }
        Store.saveProfiles(profiles.value)
    }

    fun applyProfile(p: Profile) {
        scope.launch {
            mutex.withLock {
                if (shz.value == ShzState.READY) apps.value.forEach { restoreApp(it.pkg) }
                apps.value = p.apps.filter { Sh.ok(it.pkg) && !isProtected(it.pkg) }
                saveApps()
            }
        }
    }

    fun exportAll(): String = JSONObject().put("v", 1).put("prefs", prefs.value.toJson())
        .put("apps", JSONArray(apps.value.map { it.toJson() }))
        .put("profiles", JSONArray(profiles.value.map { it.toJson() })).toString(2)

    fun exportLogs(): String = JSONObject().put("logs", JSONArray(logs.value.map { it.toJson() })).toString(2)

    fun importFrom(ctx: Context, uri: Uri): Boolean = try {
        val txt = ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        val o = JSONObject(txt)
        val p = prefsFrom(o.getJSONObject("prefs")).copy(accepted = true, autoStopped = false)
        val list = o.getJSONArray("apps").objs().map { ManagedApp.fromJson(it) }.filter { Sh.ok(it.pkg) }
        val pf = o.optJSONArray("profiles")?.objs()?.map { Profile.fromJson(it) } ?: emptyList()
        val old = apps.value
        setPrefs { p }
        apps.value = list; saveApps()
        profiles.value = pf; Store.saveProfiles(pf)
        scope.launch {
            mutex.withLock {
                if (shz.value == ShzState.READY) old.filter { x -> list.none { it.pkg == x.pkg } }.forEach { restoreApp(it.pkg) }
            }
        }
        true
    } catch (_: Throwable) { false }

    fun writeUri(ctx: Context, uri: Uri, text: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } }
        }
    }
}

// ============================================================ Service / Receiver / Activity

class TamerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Notifier.channels(this)
        Engine.init(this)
    }
}

class GuardService : Service() {
    private var job: Job? = null
    private var healthJob: Job? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> Engine.onScreenOff()
                Intent.ACTION_SCREEN_ON -> Engine.cancelSelfStop()
                Intent.ACTION_PACKAGE_ADDED ->
                    if (!i.getBooleanExtra(Intent.EXTRA_REPLACING, false)) i.data?.schemeSpecificPart?.let { Engine.onNewApp(it) }
            }
        }
    }

    private fun notifyNow() {
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(Notifier.ID_SVC, Notifier.service(this, tr(Engine.lang, "notif_text", Engine.apps.value.size)))
        }
    }

    override fun onCreate() {
        super.onCreate()
        Engine.serviceUp = true
        Engine.repostHook = { notifyNow() }
        runCatching {
            ContextCompat.registerReceiver(
                this, receiver,
                IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON) },
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            ContextCompat.registerReceiver(
                this, receiver,
                IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") },
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        job = Engine.scope.launch {
            combine(Engine.apps.map { it.size }, Engine.prefs.map { it.lang to it.watchdog }) { n, lw -> Triple(n, lw.first, lw.second) }
                .distinctUntilChanged()
                .collect { notifyNow() }
        }
        // health check: if the control loop ever stopped, start it again
        healthJob = Engine.scope.launch {
            while (isActive) {
                delay(30_000L)
                if (Engine.prefs.value.monitoring && !Engine.loopActive()) Engine.startLoop()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = Notifier.service(this, tr(Engine.lang, "notif_text", Engine.apps.value.size))
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(Notifier.ID_SVC, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(Notifier.ID_SVC, n)
        } catch (e: Exception) {   // e.g. ForegroundServiceStartNotAllowedException on Android 12+
            stopSelf(); return START_NOT_STICKY
        }
        if (!Engine.prefs.value.monitoring) { stopSelf(); return START_NOT_STICKY }
        Engine.startLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        Engine.serviceUp = false
        Engine.repostHook = null
        job?.cancel(); healthJob?.cancel()
        runCatching { unregisterReceiver(receiver) }
        Engine.stopLoop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** Buttons on notifications: new-app Yes/No, watchdog Stop, re-post when swiped. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val nm = c.getSystemService(NotificationManager::class.java)
        when (i.action) {
            Notifier.ACT_YES -> {
                nm.cancel(i.getIntExtra("nid", 0))
                val pr = goAsync()
                Engine.forceStopNow(i.getStringExtra("pkg") ?: "") { pr.finish() }
            }
            Notifier.ACT_NO -> nm.cancel(i.getIntExtra("nid", 0))
            Notifier.ACT_WD_STOP -> { Engine.setPrefs { it.copy(watchdog = false) }; Engine.repostHook?.invoke() }
            Notifier.ACT_REPOST -> Engine.repostHook?.invoke()
            Notifier.ACT_SELFSTOP -> { val pr = goAsync(); Engine.selfStopNow { pr.finish() } }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val ok = i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            i.action == "android.intent.action.QUICKBOOT_POWERON"
        val p = Engine.prefs.value
        if (ok && p.accepted && p.monitoring && !p.autoStopped) c.guard(true)
    }
}

fun Context.guard(on: Boolean) {
    val i = Intent(this, GuardService::class.java)
    try {
        if (on) ContextCompat.startForegroundService(this, i) else stopService(i)
    } catch (_: Throwable) { /* start not allowed right now (background restriction); retried on next app open */ }
}

fun Context.batteryUnrestricted(): Boolean =
    (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        handleIntent(intent)
        Engine.resumeFromAutoStop()
        Engine.ensureService()
        setContent { TamerTheme { Root() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        i?.getStringExtra("add_pkg")?.let { Engine.pendingAdd.value = it }
    }

    override fun onResume() {
        super.onResume()
        Engine.refreshShizuku()
        Engine.resumeFromAutoStop()
        Engine.ensureService()
    }
}

// ============================================================ Helpers

fun toast(c: Context, s: String) = Toast.makeText(c, s, Toast.LENGTH_SHORT).show()

fun copyText(c: Context, s: String) {
    (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("pkg", s))
    toast(c, tr(Engine.lang, "copied"))
}

fun openInfo(c: Context, pkg: String) {
    c.startActivity(
        Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

fun openShizuku(ctx: Context) {
    val i = ctx.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
    if (i != null) ctx.startActivity(i) else toast(ctx, tr(Engine.lang, "need_shz"))
}

fun grantShizuku(ctx: Context) {
    try {
        if (Shizuku.pingBinder() && !Shizuku.shouldShowRequestPermissionRationale()) {
            Shizuku.requestPermission(100); return
        }
    } catch (_: Throwable) {}
    openShizuku(ctx)
}

fun requireShz(ctx: Context): Boolean {
    if (Engine.shz.value == ShzState.READY) return true
    toast(ctx, tr(Engine.lang, "need_shz")); return false
}

fun shizukuVersion(ctx: Context): String = try {
    ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0).versionName ?: "?"
} catch (_: Throwable) { "—" }

// ============================================================ Theme

class Palette(
    val bg: Color, val card: Color, val cardSel: Color, val cardManaged: Color, val cardBad: Color,
    val line: Color, val muted: Color, val text: Color,
    val green: Color, val amber: Color, val red: Color, val blue: Color, val onPrimary: Color
)

private val DarkPalette = Palette(
    bg = Color(0xFF0D1A1F), card = Color(0xFF16262C), cardSel = Color(0xFF173A30),
    cardManaged = Color(0xFF131E22), cardBad = Color(0xFF2A1A1C), line = Color(0xFF24383F),
    muted = Color(0xFF8FA3A8), text = Color(0xFFE6EEEC),
    green = Color(0xFF3DDC84), amber = Color(0xFFFFB74D), red = Color(0xFFFF6B6B), blue = Color(0xFF64B5F6),
    onPrimary = Color(0xFF00210F)
)

private val LightPalette = Palette(
    bg = Color(0xFFF4F8F7), card = Color(0xFFFFFFFF), cardSel = Color(0xFFDDF3E6),
    cardManaged = Color(0xFFECEFF0), cardBad = Color(0xFFFDE8E8), line = Color(0xFFD3DEDC),
    muted = Color(0xFF5C7075), text = Color(0xFF14262B),
    green = Color(0xFF138A4A), amber = Color(0xFFB26A00), red = Color(0xFFD32F2F), blue = Color(0xFF1565C0),
    onPrimary = Color(0xFFFFFFFF)
)

val LocalPalette = staticCompositionLocalOf { DarkPalette }

private val Bg: Color @Composable get() = LocalPalette.current.bg
private val Card: Color @Composable get() = LocalPalette.current.card
private val CardSel: Color @Composable get() = LocalPalette.current.cardSel
private val CardManaged: Color @Composable get() = LocalPalette.current.cardManaged
private val CardBad: Color @Composable get() = LocalPalette.current.cardBad
private val Line: Color @Composable get() = LocalPalette.current.line
private val Muted: Color @Composable get() = LocalPalette.current.muted
private val TextMain: Color @Composable get() = LocalPalette.current.text
private val Green: Color @Composable get() = LocalPalette.current.green
private val Amber: Color @Composable get() = LocalPalette.current.amber
private val Red: Color @Composable get() = LocalPalette.current.red
private val Blue: Color @Composable get() = LocalPalette.current.blue

@Composable
fun Mode.color(): Color = when (this) { Mode.GENTLE -> Green; Mode.BALANCED -> Amber; Mode.EXTREME -> Red }

@Composable
fun TamerTheme(content: @Composable () -> Unit) {
    val prefs by Engine.prefs.collectAsState()
    val dark = when (prefs.theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val pal = if (dark) DarkPalette else LightPalette
    val act = LocalContext.current as? ComponentActivity
    DisposableEffect(dark) {
        val tr = android.graphics.Color.TRANSPARENT
        val style = if (dark) SystemBarStyle.dark(tr) else SystemBarStyle.light(tr, tr)
        act?.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        onDispose { }
    }
    val scheme = if (dark) darkColorScheme(
        primary = pal.green, onPrimary = pal.onPrimary, secondary = pal.green,
        background = pal.bg, onBackground = pal.text, surface = pal.card, onSurface = pal.text,
        surfaceVariant = pal.card, onSurfaceVariant = pal.muted, outline = pal.line,
        surfaceContainer = pal.card, surfaceContainerHigh = pal.card, surfaceContainerHighest = pal.card, surfaceContainerLow = pal.card
    ) else lightColorScheme(
        primary = pal.green, onPrimary = pal.onPrimary, secondary = pal.green,
        background = pal.bg, onBackground = pal.text, surface = pal.card, onSurface = pal.text,
        surfaceVariant = pal.card, onSurfaceVariant = pal.muted, outline = pal.line,
        surfaceContainer = pal.card, surfaceContainerHigh = pal.card, surfaceContainerHighest = pal.card, surfaceContainerLow = pal.card
    )
    CompositionLocalProvider(LocalPalette provides pal) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

// ============================================================ Shared components

object IconCache {
    private val c = LruCache<String, ImageBitmap>(200)
    fun get(p: String): ImageBitmap? = c.get(p)
    fun load(ctx: Context, p: String): ImageBitmap? = try {
        ctx.packageManager.getApplicationIcon(p).toBitmap(96, 96).asImageBitmap().also { c.put(p, it) }
    } catch (_: Throwable) { null }
}

@Composable
fun AppIcon(pkg: String, size: Dp = 44.dp) {
    val ctx = LocalContext.current
    val bmp by produceState<ImageBitmap?>(IconCache.get(pkg), pkg) {
        if (value == null) value = withContext(Dispatchers.IO) { IconCache.load(ctx, pkg) }
    }
    val b = bmp
    if (b != null) Image(b, null, Modifier.size(size).clip(RoundedCornerShape(size / 4)))
    else Box(Modifier.size(size).clip(RoundedCornerShape(size / 4)).background(Line))
}

@Composable
fun Tag(text: String, c: Color) {
    Text(
        text, color = c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(c.copy(alpha = .16f)).padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

@Composable
fun chipColors() = FilterChipDefaults.filterChipColors(
    selectedContainerColor = Green.copy(alpha = .2f), selectedLabelColor = Green
)

// ============================================================ Root / Privacy / Scaffold

@Composable
fun Root() {
    val prefs by Engine.prefs.collectAsState()
    val ctx = LocalContext.current
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    CompositionLocalProvider(
        LocalLang provides prefs.lang,
        LocalLayoutDirection provides if (prefs.lang == Lang.AR) LayoutDirection.Rtl else LayoutDirection.Ltr
    ) {
        Surface(Modifier.fillMaxSize(), color = Bg) {
            if (!prefs.accepted) {
                PrivacyScreen {
                    Engine.setPrefs { it.copy(accepted = true) }
                    if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    if (Engine.prefs.value.monitoring) ctx.guard(true)
                }
            } else MainScaffold()
        }
    }
}

@Composable
fun PrivacyScreen(onAccept: () -> Unit) {
    var checked by remember { mutableStateOf(false) }
    val lang = LocalLang.current
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(20.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Lang.values().forEach { l ->
                FilterChip(l == lang, { Engine.setPrefs { p -> p.copy(lang = l) } }, { Text(l.native) }, colors = chipColors())
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 16.dp)) {
            Icon(Icons.Default.Android, null, tint = Green, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(8.dp))
            Text(t("priv_title"), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(t("priv_body"), color = Muted)
            Spacer(Modifier.height(20.dp))
            Text(t("caution"), color = Amber, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(8.dp))
            listOf("c8", "c1", "c2", "c3", "c4", "c5", "c6", "c7").forEach {
                Row(Modifier.padding(vertical = 5.dp)) {
                    Text("•  ", color = Amber)
                    Text(t(it), fontSize = 14.sp)
                }
            }
        }
        Row(Modifier.fillMaxWidth().clickable { checked = !checked }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked, { checked = it })
            Text(t("agree"))
        }
        Button(onClick = onAccept, enabled = checked, modifier = Modifier.fillMaxWidth()) { Text(t("confirm")) }
    }
}

@Composable
fun MainScaffold() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Scaffold(
        containerColor = Bg,
        bottomBar = {
            NavigationBar(containerColor = Card) {
                val items = listOf(
                    Triple("apps", Icons.Default.Apps, 0),
                    Triple("logs", Icons.AutoMirrored.Filled.List, 1),
                    Triple("settings", Icons.Default.Settings, 2)
                )
                items.forEach { (k, ic, i) ->
                    NavigationBarItem(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Icon(ic, null) }, label = { Text(t(k)) },
                        colors = NavigationBarItemDefaults.colors(indicatorColor = Green.copy(alpha = .2f), selectedIconColor = Green, selectedTextColor = Green)
                    )
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) { 0 -> AppsScreen(); 1 -> LogsScreen(); else -> SettingsScreen() }
        }
    }
}

// ============================================================ Apps screen

data class SheetReq(val targets: List<ManagedApp>, val isNew: Boolean)

@Composable
fun ShizukuCard(state: ShzState, onSyncAll: () -> Unit) {
    val ctx = LocalContext.current
    val ver = remember(state) { shizukuVersion(ctx) }
    val ok = state == ShzState.READY
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (ok) CardSel else Card)
            .border(1.dp, if (ok) Green.copy(alpha = .4f) else Red.copy(alpha = .5f), RoundedCornerShape(16.dp)).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(if (ok) Green else Red))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                when (state) { ShzState.READY -> t("shz_ok"); ShzState.NO_PERM -> t("shz_perm"); ShzState.OFF -> t("shz_off") },
                fontWeight = FontWeight.SemiBold
            )
            Text("v$ver" + if (ok) " • " + t("running") else "", color = Muted, fontSize = 12.sp)
        }
        when (state) {
            ShzState.READY -> OutlinedButton(onClick = onSyncAll, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Text(t("sync_all"), fontSize = 12.sp, color = Green, maxLines = 2, textAlign = TextAlign.Center)
            }
            ShzState.NO_PERM -> Button(onClick = { grantShizuku(ctx) }) { Text(t("grant")) }
            ShzState.OFF -> Button(onClick = { openShizuku(ctx) }) { Text(t("open_shz")) }
        }
    }
}

@Composable
fun AppRow(
    a: ManagedApp, now: Long, inUse: Boolean, selecting: Boolean, checked: Boolean,
    onClick: () -> Unit, onLong: () -> Unit, menu: @Composable () -> Unit
) {
    val st = a.state(now)
    val c = a.mode.color()
    val counting = st == AppState.RUNNING && !inUse && a.bgSince > 0L
    val pct = if (counting) ((now - a.bgSince) * 100 / (a.timerMin * 60_000L)).toInt().coerceIn(0, 100) else 0
    val managed = st == AppState.SLEEPING
    val bad = st == AppState.UNMANAGEABLE
    val shape = RoundedCornerShape(14.dp)
    val bg = when { checked -> CardSel; managed -> CardManaged; bad -> CardBad; else -> Card }
    val border = when { checked -> Green.copy(alpha = .5f); bad -> Red.copy(alpha = .6f); else -> Line }
    val statusTxt = when { inUse -> t("in_use"); managed -> t("st_ctrl"); a.alive -> t("running"); else -> t("st_stopped") }
    val statusCol = if (inUse || (a.alive && !managed)) Green else Muted
    val overRam = a.ramLimitMb > 0 && a.ramMb > a.ramLimitMb
    val ramTxt = if (a.ramLimitMb > 0) t("ram_lim", a.ramMb, a.ramLimitMb) else t("ram_now", a.ramMb)
    Box {
        Column(
            Modifier.fillMaxWidth().clip(shape).background(bg).border(1.dp, border, shape)
                .combinedClickable(onClick = onClick, onLongClick = onLong).padding(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selecting) { Checkbox(checked, null); Spacer(Modifier.width(8.dp)) }
                AppIcon(a.pkg, 44.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(a.label, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (managed) Muted else TextMain)
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Tag(statusTxt, statusCol)
                        Text("  $ramTxt", color = if (overRam) Red else Muted, fontSize = 11.sp)
                    }
                }
                Column(horizontalAlignment = Alignment.End) {
                    Tag(t(a.mode.key), if (managed) Muted else c)
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Schedule, null, tint = if (managed) Muted else c, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(fmtMin(a.timerMin), color = if (managed) Muted else c, fontSize = 12.sp)
                    }
                }
            }
            when {
                bad -> {
                    Spacer(Modifier.height(10.dp))
                    LinearProgressIndicator(progress = { 1f }, color = Red, trackColor = Line, modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape))
                    Text(t("cant_manage"), color = Red, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
                st == AppState.SYNCING -> {
                    val left = ((a.syncUntil - now) / 1000).coerceAtLeast(0)
                    Spacer(Modifier.height(10.dp))
                    Text(t("sync_left", "%d:%02d".format(left / 60, left % 60)), color = Blue, fontSize = 12.sp)
                }
                managed -> {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Check, null, tint = Muted, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(t("done_managed"), color = Muted, fontSize = 12.sp)
                    }
                }
                counting && pct >= 100 -> {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), color = c, strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(t("working"), color = c, fontSize = 12.sp)
                    }
                }
                counting -> {
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LinearProgressIndicator(
                            progress = { pct / 100f }, color = c, trackColor = Line,
                            modifier = Modifier.weight(1f).height(5.dp).clip(CircleShape)
                        )
                        Text("$pct%", color = c, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        }
        menu()
    }
}

@Composable
fun AppsScreen() {
    val ctx = LocalContext.current
    val allApps by Engine.apps.collectAsState()
    val apps = allApps.filter { Engine.isAvailable(it.pkg) }
    val shz by Engine.shz.collectAsState()
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var filter by rememberSaveable { mutableStateOf("all") }
    var sortBy by rememberSaveable { mutableStateOf("name") }
    var filterMenu by remember { mutableStateOf(false) }
    var sheet by remember { mutableStateOf<SheetReq?>(null) }
    var picker by remember { mutableStateOf(false) }
    var syncFor by remember { mutableStateOf<List<String>?>(null) }
    var menuPkg by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(searching) { if (searching) focus.requestFocus() }

    BackHandler(selecting || searching) {
        if (selecting) { selecting = false; selected = emptySet() } else { searching = false; query = "" }
    }

    val nowMs by produceState(System.currentTimeMillis()) { while (true) { delay(1000); value = System.currentTimeMillis() } }
    val fgNow by Engine.fgPkg.collectAsState()
    val pend by Engine.pendingAdd.collectAsState()
    LaunchedEffect(pend) {
        val pk = pend ?: return@LaunchedEffect
        Engine.pendingAdd.value = null
        if (apps.none { it.pkg == pk }) sheet = SheetReq(listOf(ManagedApp(pk, Engine.labelOf(pk))), true)
    }
    val now = nowMs
    val shown = apps.filter { a ->
        (query.isBlank() || a.label.contains(query, true) || a.pkg.contains(query, true)) && when (filter) {
            "installed" -> !a.isSystem
            "system" -> a.isSystem
            "sleeping" -> a.state(now) == AppState.SLEEPING
            "running" -> a.state(now) == AppState.RUNNING
            else -> true
        }
    }.let { l -> if (sortBy == "ram") l.sortedByDescending { it.ramMb } else l.sortedBy { it.label.lowercase() } }

    Column(Modifier.fillMaxSize()) {
        // ---- top bar
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) {
                IconButton({ selecting = false; selected = emptySet() }) { Icon(Icons.Default.Close, null) }
                Text(t("sel_n", selected.size), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                IconButton({ selected = if (selected.size == shown.size) emptySet() else shown.map { it.pkg }.toSet() }) {
                    Icon(Icons.Default.DoneAll, null)
                }
                Button(
                    onClick = { sheet = SheetReq(apps.filter { it.pkg in selected }, false) },
                    enabled = selected.isNotEmpty()
                ) { Icon(Icons.Default.Check, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(t("confirm")) }
            } else if (searching) {
                IconButton({ searching = false; query = "" }) { Icon(Icons.Default.Close, null) }
                OutlinedTextField(
                    query, { query = it }, singleLine = true, placeholder = { Text(t("search")) },
                    modifier = Modifier.weight(1f).focusRequester(focus)
                )
            } else {
                Icon(Icons.Default.Android, null, tint = Green, modifier = Modifier.padding(start = 8.dp).size(30.dp))
                Spacer(Modifier.width(10.dp))
                Text("AppTamer", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton({ searching = true }) { Icon(Icons.Default.Search, null) }
                IconButton({ selecting = true }) { Icon(Icons.Default.DoneAll, null) }
                IconButton({ Engine.refreshShizuku(); Engine.refreshNow() }) { Icon(Icons.Default.Refresh, null) }
            }
        }

        Box(Modifier.weight(1f)) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item { ShizukuCard(shz) { if (requireShz(ctx)) syncFor = apps.map { it.pkg } } }
                item {
                    if (selecting) Text(t("sel_hint", selected.size, apps.size), color = Muted, fontSize = 13.sp)
                    else Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(t("managed", apps.size), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Box {
                            OutlinedButton({ filterMenu = true }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                                Icon(Icons.Default.FilterList, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(t("filter"))
                            }
                            DropdownMenu(filterMenu, { filterMenu = false }, modifier = Modifier.background(Card)) {
                                listOf("all" to "f_all", "installed" to "f_inst", "system" to "f_sys", "sleeping" to "sleeping", "running" to "running").forEach { (k, lk) ->
                                    DropdownMenuItem({ Text((if (filter == k) "✓ " else "    ") + t(lk)) }, { filter = k; filterMenu = false })
                                }
                                HorizontalDivider()
                                listOf("name" to "sort_name", "ram" to "sort_ram").forEach { (k, lk) ->
                                    DropdownMenuItem({ Text((if (sortBy == k) "✓ " else "    ") + t(lk)) }, { sortBy = k; filterMenu = false })
                                }
                            }
                        }
                    }
                }
                if (shown.isEmpty()) item { Text(t("no_apps"), color = Muted, modifier = Modifier.padding(24.dp)) }
                items(shown, key = { it.pkg }) { a ->
                    AppRow(
                        a, now, a.pkg == fgNow, selecting, a.pkg in selected,
                        onClick = {
                            if (selecting) selected = if (a.pkg in selected) selected - a.pkg else selected + a.pkg
                            else sheet = SheetReq(listOf(a), false)
                        },
                        onLong = { if (!selecting) menuPkg = a.pkg }
                    ) {
                        DropdownMenu(menuPkg == a.pkg, { menuPkg = null }, modifier = Modifier.background(Card)) {
                            DropdownMenuItem(
                                { Text(t("m_pkg", a.pkg), fontSize = 12.sp, color = Muted) },
                                { copyText(ctx, a.pkg); menuPkg = null },
                                leadingIcon = { Icon(Icons.Default.ContentCopy, null) }
                            )
                            DropdownMenuItem({ Text(t("m_info")) }, { openInfo(ctx, a.pkg); menuPkg = null }, leadingIcon = { Icon(Icons.Default.Info, null) })
                            DropdownMenuItem({ Text(t("m_sync")) }, { menuPkg = null; if (requireShz(ctx)) syncFor = listOf(a.pkg) }, leadingIcon = { Icon(Icons.Default.Sync, null) })
                            if (a.unmanageable) DropdownMenuItem({ Text(t("m_retry")) }, { Engine.retry(a.pkg); menuPkg = null }, leadingIcon = { Icon(Icons.Default.Replay, null) })
                            DropdownMenuItem({ Text(t("m_protect")) }, { Engine.protect(a.pkg); menuPkg = null }, leadingIcon = { Icon(Icons.Default.Lock, null) })
                            DropdownMenuItem({ Text(t("m_remove"), color = Red) }, { Engine.remove(a.pkg); menuPkg = null }, leadingIcon = { Icon(Icons.Default.Delete, null, tint = Red) })
                        }
                    }
                }
            }
            if (!selecting) FloatingActionButton(
                onClick = { picker = true }, containerColor = Green, contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
            ) { Icon(Icons.Default.Add, null) }
        }
    }

    sheet?.let { req ->
        ConfigSheet(
            targets = req.targets, isNew = req.isNew, onDismiss = { sheet = null },
            onApply = { m, tm, ram ->
                Engine.configure(req.targets, m, tm, ram)
                sheet = null; selecting = false; selected = emptySet()
            },
            onSyncNow = { sheet = null; if (requireShz(ctx)) syncFor = req.targets.map { it.pkg } }
        )
    }
    if (picker) AppPicker(t("add_apps"), apps.map { it.pkg }.toSet(), { picker = false }) { entries ->
        picker = false
        sheet = SheetReq(entries.map { ManagedApp(it.pkg, it.label, it.system) }, true)
    }
    syncFor?.let { pk ->
        SyncDialog({ syncFor = null }) { mins -> Engine.syncApps(pk, mins); syncFor = null }
    }
}

// ============================================================ Sheets / dialogs / picker

@Composable
fun ModeCard(m: Mode, sel: Boolean, mod: Modifier, onClick: () -> Unit) {
    val c = m.color()
    val shape = RoundedCornerShape(12.dp)
    Column(
        mod.clip(shape).background(if (sel) c.copy(alpha = .14f) else Bg)
            .border(if (sel) 2.dp else 1.dp, if (sel) c else Line, shape)
            .clickable(onClick = onClick).padding(10.dp)
    ) {
        if (m == Mode.BALANCED) Text("★ " + t("recommended"), color = Green, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Text(t(m.key), color = c, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        Spacer(Modifier.height(4.dp))
        Text(t(m.key + "_d"), color = Muted, fontSize = 11.sp, lineHeight = 14.sp)
    }
}

@Composable
fun ConfigSheet(
    targets: List<ManagedApp>, isNew: Boolean, onDismiss: () -> Unit,
    onApply: (Mode, Int, Int) -> Unit, onSyncNow: () -> Unit
) {
    val first = targets.first()
    val single = targets.size == 1 && !isNew
    var mode by remember { mutableStateOf(first.mode) }
    var idx by remember {
        mutableIntStateOf(TIMER_STEPS.indexOfFirst { it >= first.timerMin }.let { if (it < 0) TIMER_STEPS.lastIndex else it })
    }
    var ram by remember { mutableIntStateOf(first.ramLimitMb) }
    ModalBottomSheet(
        onDismissRequest = onDismiss, containerColor = Card,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (single) { AppIcon(first.pkg, 40.dp); Spacer(Modifier.width(12.dp)) }
                Column {
                    Text(if (single) first.label else t("cfg_n", targets.size), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(
                        if (single) t("cfg_one") else targets.joinToString(", ") { it.label },
                        color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.height(IntrinsicSize.Max).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Mode.values().forEach { m -> ModeCard(m, m == mode, Modifier.weight(1f).fillMaxHeight()) { mode = m } }
            }
            if (mode == Mode.BALANCED) Text(t("rec_text"), color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))

            Spacer(Modifier.height(20.dp))
            Text(t("timer") + " (1m - 24h)", color = Muted, fontSize = 13.sp)
            Text(fmtMin(TIMER_STEPS[idx]), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Slider(
                value = idx.toFloat(), onValueChange = { idx = it.roundToInt() },
                valueRange = 0f..TIMER_STEPS.lastIndex.toFloat(), steps = TIMER_STEPS.size - 2,
                colors = SliderDefaults.colors(thumbColor = Green, activeTrackColor = Green, inactiveTrackColor = Line)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("1m", color = Muted, fontSize = 11.sp); Text("24h", color = Muted, fontSize = 11.sp)
            }
            Text(t("timer_d"), color = Muted, fontSize = 12.sp)

            Spacer(Modifier.height(16.dp))
            Text(t("ram_limit") + " (400 MB - 1 GB)", color = Muted, fontSize = 13.sp)
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RAM_OPTS.forEach { v ->
                    FilterChip(
                        ram == v, { ram = v },
                        { Text(if (v == 0) t("off") else if (v == 1024) "1 GB" else "$v MB") }, colors = chipColors()
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            if (single) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onSyncNow, Modifier.weight(1f)) { Text(t("sync_now")) }
                Button({ onApply(mode, TIMER_STEPS[idx], ram) }, Modifier.weight(1f)) { Text(t("save")) }
            } else Button({ onApply(mode, TIMER_STEPS[idx], ram) }, Modifier.fillMaxWidth()) { Text(t("apply_n", targets.size)) }
        }
    }
}

@Composable
fun SyncDialog(onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var sel by remember { mutableIntStateOf(15) }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Card,
        title = { Text(t("sync_for")) },
        text = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SYNC_OPTS.forEach { m -> FilterChip(sel == m, { sel = m }, { Text(fmtMin(m)) }, colors = chipColors()) }
            }
        },
        confirmButton = { TextButton({ onPick(sel) }) { Text(t("ok")) } },
        dismissButton = { TextButton(onDismiss) { Text(t("cancel")) } }
    )
}

data class PickEntry(val pkg: String, val label: String, val system: Boolean)

private fun loadEntries(ctx: Context): List<PickEntry> {
    val pm = ctx.packageManager
    return pm.getInstalledApplications(0)
        .filter { it.packageName != ctx.packageName && it.enabled && (it.flags and ApplicationInfo.FLAG_SUSPENDED) == 0 }
        .map {
            PickEntry(
                it.packageName, pm.getApplicationLabel(it).toString(),
                (it.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
            )
        }.sortedBy { it.label.lowercase() }
}

@Composable
fun AppPicker(title: String, exclude: Set<String>, onDismiss: () -> Unit, onPicked: (List<PickEntry>) -> Unit) {
    val ctx = LocalContext.current
    val all by produceState<List<PickEntry>?>(null) { value = withContext(Dispatchers.IO) { loadEntries(ctx) } }
    var q by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("installed") }
    var sel by remember { mutableStateOf(setOf<String>()) }
    val list = all?.filter {
        it.pkg !in exclude && (q.isBlank() || it.label.contains(q, true) || it.pkg.contains(q, true)) &&
            when (kind) {
                "installed" -> !it.system; "system" -> it.system
                else -> true
            }
    } ?: emptyList()

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Bg) {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onDismiss) { Icon(Icons.Default.Close, null) }
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
                OutlinedTextField(
                    q, { q = it }, singleLine = true, placeholder = { Text(t("search")) },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                )
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("installed" to "f_inst", "system" to "f_sys", "all" to "f_all").forEach { (k, lk) ->
                        FilterChip(kind == k, { kind = k }, { Text(t(lk)) }, colors = chipColors())
                    }
                }
                if (all == null) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Green) }
                else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    items(list, key = { it.pkg }) { e ->
                        val locked = Engine.isHardProtected(e.pkg)
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !locked) { sel = if (e.pkg in sel) sel - e.pkg else sel + e.pkg }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (locked) Icon(Icons.Default.Lock, null, tint = Muted, modifier = Modifier.padding(12.dp).size(24.dp))
                            else Checkbox(e.pkg in sel, null, modifier = Modifier.padding(horizontal = 12.dp))
                            AppIcon(e.pkg, 40.dp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(e.label, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (locked) Muted else TextMain)
                                Text(if (locked) t("locked") else e.pkg, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                Button(
                    onClick = { onPicked(list.filter { it.pkg in sel } + (all ?: emptyList()).filter { it.pkg in sel && list.none { l -> l.pkg == it.pkg } }) },
                    enabled = sel.isNotEmpty(), modifier = Modifier.fillMaxWidth().padding(16.dp)
                ) { Text(t("confirm") + " (${sel.size})") }
            }
        }
    }
}

// ============================================================ Logs screen

@Composable
fun LogsScreen() {
    val ctx = LocalContext.current
    val l = LocalLang.current
    val logs by Engine.logs.collectAsState()
    val apps by Engine.apps.collectAsState()
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val acts = logs.filter { it.kind == "tame" || it.kind == "screen" || it.kind == "ram" }
    val perApp = acts.groupBy { it.pkg }.map { (p, v) -> Triple(v.first().label.ifEmpty { p }, v.size, v.sumOf { it.ram }) }
        .sortedByDescending { it.second }.take(8)
    val exportL = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        if (u != null) Engine.writeUri(ctx, u, Engine.exportLogs())
    }

    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(t("logs"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton({ exportL.launch("apptamer-logs.json") }) { Text(t("export")) }
                TextButton({ Engine.clearLogs() }) { Text(t("clear"), color = Red) }
            }
        }
        item { AdvancedSection() }
        item {
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).padding(14.dp)) {
                Text(t("stats"), fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(t("st_actions", acts.size), color = Muted, fontSize = 13.sp)
                Text(t("st_ram", acts.sumOf { it.ram }), color = Muted, fontSize = 13.sp)
                Text(t("st_fail", apps.count { it.unmanageable }), color = if (apps.any { it.unmanageable }) Red else Muted, fontSize = 13.sp)
                if (perApp.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Line)
                perApp.forEach { (name, n, ram) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                        Text("×$n" + if (ram > 0) "  ~${ram} MB" else "", color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
        if (logs.isEmpty()) item { Text(t("no_logs"), color = Muted, modifier = Modifier.padding(24.dp)) }
        items(logs) { e ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Card).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (e.pkg.isNotEmpty()) AppIcon(e.pkg, 32.dp) else Icon(Icons.Default.Android, null, tint = Green, modifier = Modifier.size(32.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(e.label.ifEmpty { "AppTamer" }, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        tr(l, "lg_" + e.kind, argLoc(l, e.a), argLoc(l, e.b), argLoc(l, e.c)),
                        color = if (e.ok) Muted else Red, fontSize = 12.sp
                    )
                }
                Text(fmt.format(e.time), color = Muted, fontSize = 10.sp)
            }
        }
    }
}

// ============================================================ Settings screen

@Composable
fun SectionTitle(s: String) = Text(s, color = Green, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp, start = 4.dp))

@Composable
fun SCard(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).padding(horizontal = 14.dp, vertical = 6.dp), content = content)

@Composable
fun SRow(title: String, sub: String? = null, onClick: (() -> Unit)? = null, titleColor: Color = TextMain, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = titleColor)
            if (sub != null) Text(sub, color = Muted, fontSize = 12.sp)
        }
        trailing()
    }
}

@Composable
fun Stepper(v: Int, lo: Int, hi: Int, step: Int = 1, wrap: Boolean = false, fmt: (Int) -> String, on: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton({ on(if (v - step < lo) (if (wrap) hi else lo) else v - step) }) { Icon(Icons.Default.Remove, null) }
        Text(fmt(v), Modifier.widthIn(min = 56.dp), textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
        IconButton({ on(if (v + step > hi) (if (wrap) lo else hi) else v + step) }) { Icon(Icons.Default.Add, null) }
    }
}

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val p by Engine.prefs.collectAsState()
    var dlg by remember { mutableStateOf("") }
    val exportL = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u ->
        if (u != null) Engine.writeUri(ctx, u, Engine.exportAll())
    }
    val importL = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) toast(ctx, if (Engine.importFrom(ctx, u)) tr(p.lang, "imported") else tr(p.lang, "lg_fail", "import"))
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(t("settings"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

        SectionTitle(t("sec_general"))
        SCard {
            SRow(t("language"), p.lang.native, { dlg = "lang" }) { Icon(Icons.Default.Language, null, tint = Muted) }
            HorizontalDivider(color = Line)
            SRow(t("theme")) {}
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0 to "th_sys", 1 to "th_light", 2 to "th_dark").forEach { (v, k) ->
                    FilterChip(p.theme == v, { Engine.setPrefs { it.copy(theme = v) } }, { Text(t(k)) }, colors = chipColors())
                }
            }
            HorizontalDivider(color = Line)
            SRow(t("monitor"), t("monitor_d")) {
                Switch(p.monitoring, { v ->
                    Engine.setPrefs { it.copy(monitoring = v, watchdog = if (v) it.watchdog else false) }
                    ctx.guard(v)
                })
            }
            HorizontalDivider(color = Line)
            SRow(t("wd"), t("wd_d")) {
                Switch(p.watchdog, { v ->
                    if (!v) Engine.setPrefs { it.copy(watchdog = false) }
                    else if (ctx.batteryUnrestricted()) {
                        val ch = ctx.getSystemService(NotificationManager::class.java).getNotificationChannel(Notifier.CH_GUARD)
                        if (ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE) toast(ctx, tr(p.lang, "wd_chan_off"))
                        Engine.setPrefs { it.copy(watchdog = true, monitoring = true) }
                        ctx.guard(true)
                    } else dlg = "wd"
                })
            }
            HorizontalDivider(color = Line)
            SRow(t("ram_int")) {}
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(30, 60, 120, 300).forEach { s ->
                    FilterChip(p.ramIntervalSec == s, { Engine.setPrefs { it.copy(ramIntervalSec = s) } }, { Text(if (s < 60) "${s}s" else "${s / 60}m") }, colors = chipColors())
                }
            }
        }

        SectionTitle(t("sec_protect"))
        SCard {
            SRow(t("prot_active"), t("prot_active_d")) {
                Switch(p.protectActive, { v -> Engine.setPrefs { it.copy(protectActive = v) } })
            }
            HorizontalDivider(color = Line)
            SRow(t("prot_apps"), t("prot_apps_d") + " (${p.userProtected.size})", { dlg = "prot" }) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Muted)
            }
            HorizontalDivider(color = Line)
            SRow(t("new_alert"), t("new_alert_d")) {
                Switch(p.newAppAlert, { v -> Engine.setPrefs { it.copy(newAppAlert = v) } })
            }
        }

        SectionTitle(t("sec_auto"))
        SCard {
            SRow(t("sched"), t("sched_d")) { Switch(p.schedOn, { v -> Engine.setPrefs { it.copy(schedOn = v) } }) }
            if (p.schedOn) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t("from"), color = Muted); Spacer(Modifier.width(4.dp))
                    Stepper(p.schedStart, 0, 23, wrap = true, fmt = { "%02d:00".format(it) }) { v -> Engine.setPrefs { it.copy(schedStart = v) } }
                    Spacer(Modifier.width(8.dp))
                    Text(t("to"), color = Muted); Spacer(Modifier.width(4.dp))
                    Stepper(p.schedEnd, 0, 23, wrap = true, fmt = { "%02d:00".format(it) }) { v -> Engine.setPrefs { it.copy(schedEnd = v) } }
                }
            }
            HorizontalDivider(color = Line)
            SRow(t("batt"), t("batt_d")) { Switch(p.battOn, { v -> Engine.setPrefs { it.copy(battOn = v) } }) }
            if (p.battOn) Stepper(p.battPct, 5, 50, step = 5, fmt = { "$it%" }) { v -> Engine.setPrefs { it.copy(battPct = v) } }
            HorizontalDivider(color = Line)
            SRow(t("profiles"), t("profiles_d"), { dlg = "prof" }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Muted) }
        }

        SectionTitle(t("sec_tools"))
        SCard {
            SRow(t("selfstop"), t("selfstop_d")) { Switch(p.selfStopOn, { v -> Engine.setPrefs { it.copy(selfStopOn = v) } }) }
            if (p.selfStopOn) Stepper(p.selfStopMin, 1, 50, fmt = { "${it}m" }) { v -> Engine.setPrefs { it.copy(selfStopMin = v) } }
            HorizontalDivider(color = Line)
            SRow(t("killall"), t("killall_d")) { Switch(p.killAllOn, { v -> Engine.setPrefs { it.copy(killAllOn = v) } }) }
            if (p.killAllOn) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    KILL_OPTS.forEach { m ->
                        FilterChip(p.killAllMin == m, { Engine.setPrefs { it.copy(killAllMin = m) } }, { Text(fmtMin(m)) }, colors = chipColors())
                    }
                }
                if (p.killAllMin < 5) Text(t("killall_warn"), color = Amber, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
            }
            HorizontalDivider(color = Line)
            SRow(t("relentless"), t("relentless_d")) {
                Switch(p.relentless, { v -> Engine.setPrefs { it.copy(relentless = v) }; Engine.setRelentless(v) })
            }
        }

        SectionTitle(t("sec_data"))
        SCard {
            SRow(t("backup"), onClick = { exportL.launch("apptamer-backup.json") })
            HorizontalDivider(color = Line)
            SRow(t("import"), onClick = { importL.launch(arrayOf("application/json", "text/*", "*/*")) })
            HorizontalDivider(color = Line)
            SRow(t("restore_all"), t("restore_d"), { if (requireShz(ctx)) dlg = "restore" }, titleColor = Red)
        }

        Text(t("about"), color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 16.dp))
        Text("com.AppTamer.optimizer • v1.0.0", color = Muted, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    }

    when (dlg) {
        "lang" -> AlertDialog(
            onDismissRequest = { dlg = "" }, containerColor = Card, title = { Text(t("language")) },
            text = {
                Column {
                    Lang.values().forEach { l ->
                        Row(
                            Modifier.fillMaxWidth().clickable { Engine.setPrefs { it.copy(lang = l) }; dlg = "" }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) { RadioButton(l == p.lang, null); Spacer(Modifier.width(10.dp)); Text(l.native) }
                    }
                }
            },
            confirmButton = { TextButton({ dlg = "" }) { Text(t("done")) } }
        )
        "wd" -> AlertDialog(
            onDismissRequest = { dlg = "" }, containerColor = Card,
            title = { Text(t("wd_need_t")) }, text = { Text(t("wd_need_b")) },
            confirmButton = { TextButton({ dlg = ""; openInfo(ctx, ctx.packageName) }) { Text(t("wd_open")) } },
            dismissButton = { TextButton({ dlg = "" }) { Text(t("cancel")) } }
        )
        "prot" -> ProtectedDialog { dlg = "" }
        "prof" -> ProfilesDialog { dlg = "" }
        "restore" -> AlertDialog(
            onDismissRequest = { dlg = "" }, containerColor = Card,
            title = { Text(t("restore_all")) }, text = { Text(t("restore_q")) },
            confirmButton = { TextButton({ if (requireShz(ctx)) Engine.restoreAll(); dlg = "" }) { Text(t("confirm"), color = Red) } },
            dismissButton = { TextButton({ dlg = "" }) { Text(t("cancel")) } }
        )
    }
}

@Composable
fun ProtectedDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val p by Engine.prefs.collectAsState()
    var add by remember { mutableStateOf(false) }
    if (add) {
        AppPicker(t("prot_apps"), p.userProtected, { add = false }) { sel -> sel.forEach { Engine.protect(it.pkg) }; add = false }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Card, title = { Text(t("prot_apps")) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(p.userProtected.toList()) { pkg ->
                    val label = remember(pkg) {
                        runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIcon(pkg, 32.dp); Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(pkg, color = Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton({ Engine.unprotect(pkg) }) { Icon(Icons.Default.Delete, null, tint = Red) }
                    }
                }
            }
        },
        confirmButton = { TextButton({ add = true }) { Text(t("add_apps")) } },
        dismissButton = { TextButton(onDismiss) { Text(t("done")) } }
    )
}

@Composable
fun ProfilesDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val list by Engine.profiles.collectAsState()
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss, containerColor = Card, title = { Text(t("profiles")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                list.forEach { pr ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(pr.name, fontWeight = FontWeight.SemiBold)
                            Text("${pr.apps.size} " + t("apps"), color = Muted, fontSize = 12.sp)
                        }
                        TextButton({ Engine.applyProfile(pr); toast(ctx, tr(Engine.lang, "done")); onDismiss() }) { Text(t("apply")) }
                        IconButton({ Engine.deleteProfile(pr.name) }) { Icon(Icons.Default.Delete, null, tint = Red) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it }, label = { Text(t("pname")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton({ Engine.saveProfile(name.trim()); name = "" }, enabled = name.isNotBlank()) { Text(t("save_cur")) } },
        dismissButton = { TextButton(onDismiss) { Text(t("done")) } }
    )
}
