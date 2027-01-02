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

    /** Assiste ao vivo pelo RTSP, com e sem gravação, e confere se vídeo e som chegam. */
    @Test
    fun aoVivoEntregaVideoESom() {
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        Thread.sleep(3_000)
        for (recording in listOf(true, false)) {
            val outbox = File(context.cacheDir, "teste_vivo").apply { mkdirs() }
            val log = CopyOnWriteArrayList<String>()
            val recorder = PhoneCameraRecorder(
                context, PhoneCameraSettings(enabled = true), "Vivo",
                CloudConfig(segmentSeconds = 10, dvrEnabled = true, motionSensitivity = 2), outbox,
                recordClips = recording
            ) { log += it }
            PhoneLiveServer.start("Vivo", "12345678")
            PhoneLiveServer.lightControl = { command ->
                if (command != null) recorder.commandLight(command)
                recorder.lightState
            }
            recorder.start()
            try {
                Thread.sleep(8_000)
                val received = watch(15_000)
                assertTrue("gravando=$recording recebeu $received; $log; ${threads()}",
                    received.getOrDefault(0, 0) > 30 && received.getOrDefault(2, 0) > 50)

                // Lanterna: o comando chega, fica guardado e o vídeo continua.
                val live = CameraConfig(
                    host = "127.0.0.1", rtspPort = PhoneLiveServer.PORT, rtspPath = PhoneLiveServer.PATH,
                    password = "12345678"
                )
                PhoneLightClient.send(context, live, PhoneLightState.MOTION_ON)
                PhoneLightClient.send(context, live, PhoneLightState.ON)
                Thread.sleep(2_000)
                val light = PhoneLightClient.send(context, live, null)!!
                android.util.Log.i("MeuCFTV-Teste", "lanterna: $light")
                assertTrue("$light", light.motion)
                assertTrue(PhoneCameraStore(context).load().lightOnMotion)
                assertEquals("$light", light.available, light.on)
                val after = watch(8_000)
                assertTrue("parou com a lanterna: $after; $log", after.getOrDefault(0, 0) > 15)
                PhoneLightClient.send(context, live, PhoneLightState.MOTION_OFF)
                PhoneLightClient.send(context, live, PhoneLightState.OFF)
                Thread.sleep(1_500)
                assertEquals(false, PhoneLightClient.send(context, live, null)!!.on)
            } finally {
                recorder.stop()
                PhoneLiveServer.stop()
                PhoneLiveServer.lightControl = null
                outbox.deleteRecursively()
            }
            Thread.sleep(3_000)
        }
    }

    /** Pacotes recebidos por canal (0 = vídeo, 2 = som). */
    private fun watch(ms: Long): Map<Int, Int> {
        val counts = HashMap<Int, Int>()
        java.net.Socket("127.0.0.1", PhoneLiveServer.PORT).use { socket ->
            socket.soTimeout = 5_000
            val input = java.io.DataInputStream(java.io.BufferedInputStream(socket.getInputStream()))
            val auth = java.util.Base64.getEncoder().encodeToString("admin:12345678".toByteArray())
            val base = "rtsp://127.0.0.1:${PhoneLiveServer.PORT}${PhoneLiveServer.PATH}"
            fun send(method: String, url: String, extra: String = "") {
                socket.getOutputStream().write(
                    "$method $url RTSP/1.0\r\nCSeq: 1\r\nAuthorization: Basic $auth\r\n$extra\r\n".toByteArray()
                )
                var length = 0
                while (true) {
                    @Suppress("DEPRECATION") val line = input.readLine() ?: break
                    if (line.startsWith("Content-Length:")) length = line.substringAfter(':').trim().toInt()
                    if (line.isEmpty()) break
                }
                input.skipBytes(length)
            }
            send("DESCRIBE", base)
            send("SETUP", "$base/trackID=0", "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n")
            send("SETUP", "$base/trackID=1", "Transport: RTP/AVP/TCP;unicast;interleaved=2-3\r\n")
            send("PLAY", base)
            val until = SystemClock.elapsedRealtime() + ms
            runCatching {
                while (SystemClock.elapsedRealtime() < until) {
                    if (input.readUnsignedByte() != '$'.code) continue
                    val channel = input.readUnsignedByte()
                    val size = input.readUnsignedShort()
                    input.readFully(ByteArray(size))
                    counts[channel] = (counts[channel] ?: 0) + 1
                }
            }.onFailure { counts[-1] = 1 }
        }
        return counts
    }

    /** No Hub, uma entrada antiga dele mesmo (com IP que mudou) usa a câmera local e some da lista. */
    @Test
    fun hubNaoChamaASiMesmoPelaInternet() {
        val phones = PhoneCameraStore(context)
        val hub = HubPreferences(context)
        val before = phones.load()
        val wasHub = hub.isEnabled()
        val registry = CameraRegistry(context)
        try {
            phones.save(before.copy(enabled = true, name = "Celular Note 12"))
            hub.setEnabled(true)
            val old = registry.upsert(
                SavedCamera(
                    "cam-antiga",
                    CameraConfig(
                        name = "Celular Note 12", host = "10.9.8.7", rtspPort = PhoneLiveServer.PORT,
                        rtspPath = PhoneLiveServer.PATH, password = phones.load().livePassword
                    )
                )
            )
            registry.select(old.id)
            val routed = RemoteAccess.routeConfig(context, old.config)
            assertEquals("127.0.0.1", routed.host)
            assertEquals(PhoneLiveServer.PORT, routed.rtspPort)

            assertTrue(PhoneCameraSync.sync(context, registry))
            val own = registry.list().filter { it.config.rtspPath == PhoneLiveServer.PATH }
            assertEquals(listOf(PhoneCameraSync.LOCAL_ID), own.map { it.id })
            assertEquals("Celular Note 12", own.single().config.name)
            assertEquals(PhoneCameraSync.LOCAL_ID, registry.selected()?.id)
            assertEquals(false, PhoneCameraSync.sync(context, registry)) // estável: não fica mudando
        } finally {
            hub.setEnabled(wasHub)
            phones.save(before)
            registry.list().filter { it.config.rtspPath == PhoneLiveServer.PATH }.forEach { registry.remove(it.id) }
        }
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
