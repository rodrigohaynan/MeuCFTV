package com.rodrigohaynan.meucftv

import android.Manifest
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitFor(ms: Long, condition: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < until) {
            if (condition()) return true
            Thread.sleep(500)
        }
        return condition()
    }

    private fun threads(): String = Thread.getAllStackTraces()
        .filterKeys { it.name.startsWith("MeuCFTV") }
        .map { (thread, stack) -> thread.name + ": " + stack.take(12).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } }
        .joinToString(" || ")

    /** Câmera do celular: grava clipes que abrem, transmite ao vivo e troca de modo sem travar. */
    @Test
    fun cameraDoCelularGravaETransmite() {
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        Thread.sleep(3_000)
        val outbox = File(context.cacheDir, "teste_outbox").apply {
            deleteRecursively()
            mkdirs()
        }
        val log = CopyOnWriteArrayList<String>()
        val recorder = PhoneCameraRecorder(
            context, PhoneCameraSettings(enabled = true), "Teste",
            CloudConfig(segmentSeconds = 10, dvrEnabled = true, motionSensitivity = 2), outbox
        ) { log += it }
        fun clips() = outbox.listFiles().orEmpty().filter { it.name.endsWith(".mp4") }
        PhoneLiveServer.start("Teste", "12345678")
        recorder.start()
        try {
            val recorded = waitFor(60_000) { clips().isNotEmpty() }
            assertTrue("sem clipe normal: $log ${threads()}", recorded)

            val live = CameraConfig(
                host = "127.0.0.1", rtspPort = PhoneLiveServer.PORT, rtspPath = PhoneLiveServer.PATH,
                rtspUser = PhoneLiveServer.USER, password = "12345678"
            )
            assertEquals(200, RtspSdpProbe.describeCode(live))
            assertEquals(401, RtspSdpProbe.describeCode(live.copy(password = "errada")))

            // Troca de modo várias vezes seguidas: era aqui que a câmera ficava presa.
            recorder.setMode(PhoneCamMode.SAVING)
            recorder.setMode(PhoneCamMode.NORMAL)
            recorder.setMode(PhoneCamMode.COOLING)
            Thread.sleep(2_000)
            val before = clips().size
            val resumed = waitFor(60_000) { clips().size >= before + 1 }
            assertTrue("parou depois de trocar de modo: $log ${threads()}", resumed)

            val clip = clips().first()
            val info = MediaMetadataRetriever().apply { setDataSource(clip.absolutePath) }
            val duration = info.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0
            assertTrue("duração $duration: $log", duration > 1_000)
        } finally {
            recorder.stop()
            PhoneLiveServer.stop()
        }
        val total = clips().size
        Thread.sleep(3_000)
        assertEquals("gravou depois de parar", total, clips().size)
        assertTrue("sobrou clipe aberto", outbox.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun senhasDasCamerasSobrevivemAMudancas() {
        val registry = CameraRegistry(context)
        val saved = registry.upsert(
            SavedCamera(registry.newId(), CameraConfig(name = "Teste", host = "10.9.8.7", password = "segredo"))
        )
        try {
            registry.update(saved.id) { it.copy(host = "10.9.8.6", deviceId = "abc") }
            val read = registry.list().first { it.id == saved.id }
            assertEquals("segredo", read.config.password)
            assertEquals("10.9.8.6", read.config.host)
            assertEquals("abc", read.config.deviceId)
        } finally {
            registry.remove(saved.id)
        }
    }

    /** Acesso remoto: cria e libera conexões sem derrubar o app. */
    @Test
    fun conexaoRemotaAbreELibera() {
        repeat(3) {
            val peer = Rtc.factory(context).createPeerConnection(Rtc.config(), PeerObserver())!!
            peer.createDataChannel("ctrl", org.webrtc.DataChannel.Init())
            val offer = Rtc.createSdp(peer, offer = true)
            Rtc.setDescription(peer, offer, local = true)
            assertTrue(offer.description.contains("webrtc-datachannel"))
            Rtc.retire(peer)
            Rtc.retire(peer)
        }
        Thread.sleep(12_000)
    }
}
