package com.rodrigohaynan.meucftv

import java.net.InetAddress
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {

    // ---------- Movimento na câmera do celular ----------

    private val size = LumaMotionDetector.COLUMNS * LumaMotionDetector.ROWS

    private fun scene(random: Random, light: Int = 0) = IntArray(size) { (90 + it % 60 + light + random.nextInt(-2, 3)) }

    /** Uma pessoa pequena (4x6 blocos) na coluna [x]. */
    private fun person(cells: IntArray, x: Int): IntArray = cells.also {
        for (row in 10 until 16) for (column in x until x + 4) it[row * LumaMotionDetector.COLUMNS + column] = 220
    }

    @Test
    fun cenaParadaNaoAcusaMovimento() {
        val random = Random(1)
        val detector = LumaMotionDetector(3)
        repeat(600) { assertFalse(detector.onFrame(scene(random))) }
    }

    @Test
    fun pessoaPassandoAcusaMovimentoEmTodasAsSensibilidades() {
        for (sensitivity in 1..3) {
            val random = Random(2)
            val detector = LumaMotionDetector(sensitivity)
            repeat(50) { detector.onFrame(scene(random)) }
            val hits = (0 until 20).count { detector.onFrame(person(scene(random), it)) }
            assertTrue("sensibilidade $sensitivity: $hits", hits >= 15)
        }
    }

    @Test
    fun luzAcendendoOuNuvemNaoAcusaMovimento() {
        val random = Random(3)
        val detector = LumaMotionDetector(2)
        repeat(50) { detector.onFrame(scene(random)) }
        repeat(50) { assertFalse(detector.onFrame(scene(random, light = it))) } // clareando aos poucos
        repeat(50) { assertFalse(detector.onFrame(scene(random, light = 90))) } // luz acesa de repente
    }

    @Test
    fun movimentoDesligadoNuncaAcusa() {
        val random = Random(4)
        val detector = LumaMotionDetector(0)
        repeat(50) { assertFalse(detector.onFrame(person(scene(random), it % 20))) }
    }

    @Test
    fun amostraReduzAImagemRespeitandoALargura() {
        val width = 320
        val height = 240
        val stride = 352
        val buffer = ByteBuffer.allocate(stride * height)
        for (y in 0 until height) for (x in 0 until width) buffer.put(y * stride + x, (if (x < 160) 50 else 200).toByte())
        val out = IntArray(size)
        LumaMotionDetector.sample(buffer, width, height, stride, 1, out)
        assertEquals(50, out[0])
        assertEquals(200, out[LumaMotionDetector.COLUMNS - 1])
        assertEquals(50, out[size - LumaMotionDetector.COLUMNS])
    }

    @Test
    fun lanternaAcendendoNaoContaComoMovimento() {
        val random = Random(5)
        val detector = LumaMotionDetector(3)
        repeat(50) { detector.onFrame(scene(random)) }
        detector.restart()
        // Perto da lanterna clareia muito mais que longe.
        fun lit() = scene(random).also { for (i in 0 until size / 3) it[i] += 90 }
        repeat(60) { assertFalse(detector.onFrame(lit())) }
        val hits = (0 until 20).count { detector.onFrame(person(lit(), it)) }
        assertTrue("$hits", hits >= 15) // e volta a ver quem passa
    }

    // ---------- Lanterna ----------

    @Test
    fun lanternaSoAcendeComMovimentoSeEstiverEscuro() {
        val night = NightLight()
        night.measure(10f, 100) // dia
        night.onMotion(0, lit = false)
        assertFalse(night.wanted(1_000, motionEnabled = true, allowed = true))

        night.measure(66f, 1_600) // noite
        assertTrue(night.dark)
        night.onMotion(10_000, lit = false)
        assertTrue(night.wanted(11_000, motionEnabled = true, allowed = true))
        assertFalse(night.wanted(11_000, motionEnabled = false, allowed = true))
        assertFalse(night.wanted(11_000, motionEnabled = true, allowed = false))
        night.onMotion(35_000, lit = true) // continua alguém lá: prolonga
        assertTrue(night.wanted(60_000, motionEnabled = true, allowed = true))
        assertFalse(night.wanted(65_001, motionEnabled = true, allowed = true))
    }

    @Test
    fun lanternaPeloBotaoApagaSozinha() {
        val night = NightLight()
        night.turnOn(0)
        assertTrue(night.wanted(4 * 60_000L, motionEnabled = false, allowed = true))
        assertFalse(night.wanted(5 * 60_000L, motionEnabled = false, allowed = true))
        night.turnOn(0)
        night.turnOff()
        assertFalse(night.wanted(1, motionEnabled = false, allowed = true))
    }

    @Test
    fun situacaoDaLanternaVaiEVolta() {
        val state = PhoneLightState(available = true, on = false, motion = true, dark = true)
        assertEquals(state, PhoneLightState.decode(" " + state.encode()))
        assertEquals(PhoneLightState(), PhoneLightState.decode("lixo"))
    }

    @Test
    fun duasCamerasUmaEmbaixoDaOutra() {
        assertEquals(1, mosaicColumns(2, landscape = false))
        assertEquals(2, mosaicColumns(2, landscape = true))
        assertEquals(2, mosaicColumns(3, landscape = false))
        assertEquals(1, mosaicColumns(1, landscape = true))
    }

    @Test
    fun sdDaYooseeNaoTemSom() {
        assertTrue(CameraConfig(rtspPath = "/onvif1").subStreamIsSilent)
        assertFalse(CameraConfig(rtspPath = "/x", subPath = "/Streaming/Channels/102").subStreamIsSilent)
        assertFalse(CameraConfig(rtspPath = PhoneLiveServer.PATH).subStreamIsSilent)
    }

    // ---------- O que apagar quando enche ----------

    private val now = ClipRetention.millis("20261229-120000")!!

    private fun clip(stamp: String, size: Long = 10) = ClipRetention.Item(stamp, stamp, size)

    @Test
    fun naoApagaNadaDentroDoLimite() {
        assertTrue(ClipRetention.toDelete(listOf(clip("20261228-120000")), 10, now).isEmpty())
    }

    @Test
    fun clipeComMovimentoDuraMais() {
        val parado = clip("20261228-120000")
        val movimentoMaisVelho = clip("20261226-120000_mov")
        val movimentoMuitoVelho = clip("20261215-120000_mov")
        val queda = clip("20261227-120000_queda")
        val order = ClipRetention.order(listOf(movimentoMaisVelho, parado, queda, movimentoMuitoVelho), now).map { it.id }
        assertEquals(
            listOf("20261215-120000_mov", "20261228-120000", "20261226-120000_mov", "20261227-120000_queda"),
            order
        )
    }

    @Test
    fun apagaSoONecessario() {
        val clips = (10..19).map { clip("20261228-${it}0000", 100) }
        val removed = ClipRetention.toDelete(clips, 850, now)
        assertEquals(listOf("20261228-100000", "20261228-110000"), removed.map { it.id })
    }

    // ---------- Segurança da rede ----------

    @Test
    fun soRedeLocalFalaComOHub() {
        fun local(ip: String) = NetRules.isLocalPeer(InetAddress.getByName(ip))
        listOf("127.0.0.1", "192.168.15.5", "10.0.0.2", "172.16.3.4", "100.100.1.1", "fe80::1", "fd12:3456::1", "::1")
            .forEach { assertTrue(it, local(it)) }
        listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "2804:14c::1").forEach { assertFalse(it, local(it)) }
        assertFalse(NetRules.isLocalPeer(null))
    }

    @Test
    fun enderecoMalFormadoNaoEhPrivado() {
        assertFalse(NetRules.isPrivate("10.x.1.2.3"))
        assertFalse(NetRules.isPrivate("exemplo.com"))
        assertFalse(NetRules.isPrivate("192.168.1.999"))
    }

    @Test
    fun tunelSoAbreCameras() {
        val cameras = setOf("192.168.15.7" to 22)
        fun allowed(host: String, port: Int) = NetRules.tunnelAllowed(host, port, cameras, 8556)
        assertTrue(allowed("192.168.15.5", 554))
        assertTrue(allowed("192.168.15.5", 8899))
        assertTrue(allowed("127.0.0.1", 8556))
        assertTrue(allowed("192.168.15.7", 22)) // câmera cadastrada nessa porta
        assertFalse(allowed("127.0.0.1", 5555))
        assertFalse(allowed("192.168.15.5", 445))
        assertFalse(allowed("192.168.15.5", 22))
        assertFalse(allowed("8.8.8.8", 554))
        assertFalse(allowed("192.168.15.5", 0))
    }

    @Test
    fun senhaErradaMuitasVezesTrava() {
        var time = 0L
        val guard = LoginGuard(maxFailures = 3, blockMs = 1_000) { time }
        repeat(2) { guard.failed("a") }
        assertFalse(guard.isBlocked("a"))
        guard.failed("a")
        assertTrue(guard.isBlocked("a"))
        assertFalse(guard.isBlocked("b"))
        time = 1_500
        assertFalse(guard.isBlocked("a"))
        repeat(2) { guard.failed("a") }
        guard.succeeded("a")
        guard.failed("a")
        assertFalse(guard.isBlocked("a"))
    }

    // ---------- Câmera que mudou de IP ----------

    @Test
    fun mudancasDeIpEmSequencia() {
        val first = CameraMoves.merge(emptyMap(), "192.168.0.5", "192.168.0.9")
        val second = CameraMoves.merge(first, "192.168.0.9", "192.168.0.12")
        assertEquals("192.168.0.12", second["192.168.0.5"])
        assertEquals("192.168.0.12", second["192.168.0.9"])
        val back = CameraMoves.merge(second, "192.168.0.12", "192.168.0.5")
        assertNull(back["192.168.0.5"])
        assertEquals("192.168.0.5", back["192.168.0.12"])
    }

    @Test
    fun leAIdentidadeOnvif() {
        val xml = """<e:Envelope><e:Body><d:ProbeMatches><d:ProbeMatch>
            <a:EndpointReference><a:Address>urn:uuid:5f5a69c2-e0ae-504f-829b-00aabbccddee</a:Address></a:EndpointReference>
            <d:Scopes>onvif://www.onvif.org/name/IPC onvif://www.onvif.org/hardware/NVT</d:Scopes>
            <d:XAddrs>http://192.168.0.3:8899/onvif/device_service</d:XAddrs>
            </d:ProbeMatch></d:ProbeMatches></e:Body></e:Envelope>"""
        val camera = CameraDiscovery.parseProbeMatch(xml, "192.168.0.3")!!
        assertEquals("5f5a69c2-e0ae-504f-829b-00aabbccddee", camera.deviceId)
        assertEquals(8899, camera.onvifPort)
        assertEquals("IPC", camera.name)
    }

    // ---------- Avisos, versão, temperatura, nomes ----------

    @Test
    fun avisaUmaVezQuandoOHubSome() {
        val minute = 60_000L
        assertEquals(HubAliveMonitor.Action.NONE, HubAliveMonitor.decide(100 * minute, 110 * minute, false))
        assertEquals(HubAliveMonitor.Action.WARN, HubAliveMonitor.decide(100 * minute, 130 * minute, false))
        assertEquals(HubAliveMonitor.Action.NONE, HubAliveMonitor.decide(100 * minute, 160 * minute, true))
        assertEquals(HubAliveMonitor.Action.BACK, HubAliveMonitor.decide(159 * minute, 160 * minute, true))
        assertEquals(HubAliveMonitor.Action.NONE, HubAliveMonitor.decide(0, 160 * minute, false))
    }

    @Test
    fun comparaVersoes() {
        assertTrue(UpdateChecker.isNewer("v0.20.0-build120", "0.19.5"))
        assertTrue(UpdateChecker.isNewer("v0.20.10-build130", "0.20.9"))
        assertFalse(UpdateChecker.isNewer("v0.20.0-build120", "0.20.0"))
        assertFalse(UpdateChecker.isNewer("v0.19.5-build116", "0.20.0"))
    }

    @Test
    fun temperaturaNaoFicaTrocandoDeModo() {
        assertFalse(DeviceHeat.next(false, 44f, false))
        assertTrue(DeviceHeat.next(false, 45f, false))
        assertTrue(DeviceHeat.next(true, 43f, false))
        assertFalse(DeviceHeat.next(true, 40f, false))
        assertTrue(DeviceHeat.next(false, 30f, true))
    }

    @Test
    fun nomesDosClipes() {
        val key = DvrKeys.keyForLocalName("Celular-Note-12__20261208-181121_queda_mov.mp4")!!
        assertEquals("dvr/Celular-Note-12/2026-12-08/20261208-181121_queda_mov.mp4", key)
        assertTrue(DvrKeys.isMotion(key))
        assertTrue(DvrKeys.isOutage(key))
        assertNull(DvrKeys.keyForLocalName("lixo.mp4"))
        assertEquals("Camera-1" to "20261208-181121", parseLocalClipName("Camera-1__20261208-181121.mp4"))
        assertEquals("Garagem-Cafe", cameraSlug(" Garagem Café "))
    }

    @Test
    fun separaQuadrosH264() {
        val data = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 9)
        val nals = PhoneLiveServer.splitAnnexB(data)
        assertEquals(3, nals.size)
        assertArrayEquals(byteArrayOf(0x67, 1, 2), nals[0])
        assertArrayEquals(byteArrayOf(0x65, 9), nals[2])
    }

    /** Exemplo oficial da AWS para URL assinada (S3, GET /test.txt). */
    @Test
    fun assinaturaDaNuvemConfereComOExemploOficial() {
        val (_, canonical) = R2Client.presignCanonical(
            "examplebucket.s3.amazonaws.com", "/test.txt", "AKIAIOSFODNN7EXAMPLE",
            "20130524T000000Z", "20130524", "us-east-1", 86_400
        )
        assertEquals(
            "aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404",
            R2Client.signatureFor(
                "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "20130524", "20130524T000000Z", "us-east-1", canonical
            )
        )
    }

    @Test
    fun esperaEntreTentativasCresceAteUmLimite() {
        val retry = RetryState()
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 24_000L, 30_000L, 30_000L), List(6) { retry.nextDelayMs() })
    }
}
