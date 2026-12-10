package li.gkd.app.util

import android.os.Build
import android.os.SystemClock
import kotlinx.serialization.json.Json

fun monotonicTimeMillis(): Long = SystemClock.elapsedRealtime()
object JsonUtils { val default = Json { encodeDefaults = true; ignoreUnknownKeys = true } }
object AndroidTarget { val BAKLAVA get() = Build.VERSION.SDK_INT >= 36 }
