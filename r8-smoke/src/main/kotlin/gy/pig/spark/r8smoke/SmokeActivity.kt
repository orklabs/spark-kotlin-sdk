package gy.pig.spark.r8smoke

import android.app.Activity
import android.os.Bundle
import android.util.Log

/**
 * Entry point for running [SmokeExercise] inside the R8-minified release APK (`r8-smoke-release.apk`)
 * on an Android device or emulator via `adb shell am start -W -n gy.pig.spark.r8smoke/.SmokeActivity`.
 */
class SmokeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val result = SmokeExercise.runAll()
            Log.i(TAG, "PASS:$result")
        } catch (t: Throwable) {
            Log.e(TAG, "FAIL:${t::class.java.name}: ${t.message}", t)
            throw t
        } finally {
            finish()
        }
    }

    private companion object {
        private const val TAG = "SparkR8Smoke"
    }
}
