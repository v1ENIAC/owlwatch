package tr.net.projecttienediagadv.owlwatch.service

import android.Manifest
import android.os.SystemClock
import android.view.View
import android.widget.EditText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tr.net.projecttienediagadv.owlwatch.R
import tr.net.projecttienediagadv.owlwatch.net.ClosedNetworkTransport
import tr.net.projecttienediagadv.owlwatch.ui.BroadcasterActivity
import tr.net.projecttienediagadv.owlwatch.ui.MainActivity
import java.net.HttpURLConnection
import java.net.URL

@RunWith(AndroidJUnit4::class)
class BroadcasterLifecycleTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun firstViewerGetsFreshFramesAfterBroadcasterScreenIsRecreatedAndStopped() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = BroadcasterActivity.createIntent(context, MainActivity.BroadcastMode.CLOSED_NETWORK)
        ActivityScenario.launch<BroadcasterActivity>(intent).use { scenario ->
            try {
                scenario.onActivity { activity ->
                    activity.findViewById<EditText>(R.id.etLocalPin).setText(PIN)
                    activity.findViewById<View>(R.id.btnStartBroadcast).performClick()
                }
                awaitActiveScreen(scenario)
                scenario.recreate()
                scenario.moveToState(Lifecycle.State.CREATED)

                val firstSequence = awaitJpeg(afterSequence = 0)
                val nextSequence = awaitJpeg(afterSequence = firstSequence)
                assertTrue("Beklemedeki ilk izleyici yeni kare almalı", nextSequence > firstSequence)
            } finally {
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    activity.findViewById<View>(R.id.btnStopBroadcast).performClick()
                }
            }
        }
    }

    private fun awaitActiveScreen(scenario: ActivityScenario<BroadcasterActivity>) {
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var showingBroadcast = false
            scenario.onActivity { activity ->
                showingBroadcast = activity.findViewById<View>(R.id.layoutActiveBroadcast).visibility == View.VISIBLE
            }
            if (showingBroadcast) return
            SystemClock.sleep(50)
        }
        throw AssertionError("Yayın ekranı açılmadı")
    }

    private fun awaitJpeg(afterSequence: Long): Long {
        val port = ClosedNetworkTransport.DEFAULT_STREAM_PORT
        val deadline = SystemClock.elapsedRealtime() + 15_000
        var lastFailure = "Kare alınamadı"
        while (SystemClock.elapsedRealtime() < deadline) {
            val url = URL("http://127.0.0.1:$port/frame?afterSeq=$afterSequence&wait=1")
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 1_000
                connection.readTimeout = 3_000
                connection.setRequestProperty("X-Owl-Pin", PIN)
                connection.setRequestProperty("X-Owl-Viewer-Id", "lifecycle-test")
                val status = connection.responseCode
                lastFailure = "HTTP $status"
                if (status == HttpURLConnection.HTTP_OK) {
                    val sequence = connection.getHeaderField("X-Owl-Seq")?.toLongOrNull() ?: 0
                    val isJpeg = connection.inputStream.use { it.read() == 0xff && it.read() == 0xd8 }
                    if (sequence > afterSequence && isJpeg) return sequence
                    lastFailure = "Güncel JPEG alınamadı (kare sıra numarası $sequence)"
                }
            } catch (error: java.io.IOException) {
                lastFailure = error.toString()
            } finally {
                connection.disconnect()
            }
            SystemClock.sleep(100)
        }
        throw AssertionError("Yayıncı ekranı arka plandayken kare alınamadı: $lastFailure")
    }

    private companion object {
        const val PIN = "4816"
    }
}
