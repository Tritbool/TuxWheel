package io.github.tuxwheel.bms

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import io.github.tuxwheel.AppConfig
import io.github.tuxwheel.R
import io.github.tuxwheel.LoggingService
import io.github.tuxwheel.ble.BleSessionViewModel
import com.google.common.truth.Truth.assertThat
import io.github.tritbool.euc.ble.EucBleClient
import io.github.tritbool.euc.ble.core.DataCallback
import io.github.tritbool.euc.ble.models.BMSData
import io.github.tritbool.euc.ble.models.EUCData
import io.github.tritbool.euc.ble.models.EUCDevice
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.clearMocks
import io.mockk.slot
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import io.github.tuxwheel.utils.FileUtil
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.coroutines.Continuation
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BmsSessionTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var model: BleSessionViewModel
    private val client = mockk<EucBleClient>(relaxed = true)
    private var packs: List<BMSData>? = null
    private fun pack(
        index: Int,
        cells: List<Double>?,
        voltage: Double? = null,
        temps: List<Double>? = null,
        current: Double? = null,
        serialNumber: String? = null,
        firmwareVersion: String? = null
    ) = BMSData(
        index, voltage, current, null, null, null, temps, cells,
        serialNumber = serialNumber, firmwareVersion = firmwareVersion
    )
    private fun data(timestamp: Long = 1) = EUCData(
        speed = 0.0, voltage = 100.0, current = -2.0, temperature = 25.0, batteryLevel = 80,
        distance = 0.0, power = 0.0, timestamp = timestamp, rawData = byteArrayOf(),
        manufacturer = "Begode", model = "Rocket", isCharging = false, rideTime = 0,
        cellVoltages = List(50) { 9.0 }, motorTemperature = 35.0
    )
    private fun publish(
        timestamp: Long = 1,
        manufacturer: String = "Begode",
        wheelModel: String = "Rocket",
        sample: EUCData = data(timestamp)
    ) {
        model.javaClass.getDeclaredMethod("updateTelemetryData", EUCData::class.java).apply { isAccessible = true }
            .invoke(model, sample.copy(manufacturer = manufacturer, model = wheelModel))
    }

    @Before fun setup() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().putInt("versionSettings", 1).commit()
        startKoin { modules(module { single { AppConfig(context) } }) }
        model = BleSessionViewModel(context)
        model.javaClass.getDeclaredField("_eucBleClient\$delegate").apply { isAccessible = true }.set(model, lazyOf(client))
        every { client.getBMSData() } answers { packs }
    }

    @After fun cleanup() {
        model.viewModelScope.cancel()
        stopKoin()
    }

    @Test fun `partial packets retain per pack identities and never use combined EUCData cells`() {
        packs = listOf(pack(0, listOf(4.1, 4.2), 100.1, listOf(21.0, 22.0)),
            pack(1, listOf(3.7, 3.8), 99.2, listOf(31.0, 32.0)))
        publish()
        val first = model.bmsDisplay.value
        assertThat(first.packs[0].cells.take(2)).containsExactly(4.1, 4.2).inOrder()
        assertThat(first.packs[1].cells.take(2)).containsExactly(3.7, 3.8).inOrder()
        assertThat(first.packs[0].fields[R.string.bmsMinCell]).isEqualTo("4.100 V [1]")
        assertThat(first.packs[0].fields[R.string.bmsMaxCell]).isEqualTo("4.200 V [2]")
        assertThat(first.packs[0].fields[R.string.bmsCellDiff]).isEqualTo("0.100 V")
        packs = listOf(pack(1, null, temps = listOf(33.0)))
        publish(2, manufacturer = "", wheelModel = "")
        val partial = model.bmsDisplay.value
        assertThat(partial.packs[0]).isEqualTo(first.packs[0])
        assertThat(partial.packs[1].cellNum).isEqualTo(2)
        assertThat(partial.packs[1].cells.take(2)).containsExactly(3.7, 3.8).inOrder()
        assertThat(partial.packs[1].fields[R.string.bmsTemp1]).isEqualTo("33.0°C")
        assertThat(partial.packs[1].fields[R.string.bmsTemp2]).isEqualTo("32.0°C")
        assertThat(partial.wheelType).isEqualTo(first.wheelType)
        assertThat(partial.model).isEqualTo(first.model)
        packs = null
        publish(3)
        assertThat(model.bmsDisplay.value.packs[0]).isEqualTo(partial.packs[0])
        assertThat(model.bmsDisplay.value.packs[1]).isEqualTo(partial.packs[1])
        packs = listOf(pack(0, listOf(1.0)))
        publish(4)
        assertThat(first.packs[0].cells[0]).isEqualTo(4.1)
    }

    @Test fun `KingSong configured maximum and independent runtime limit survive partial packets`() {
        publish(manufacturer = "Kingsong", sample = data().copy(
            speedLimit = 40.0, wheelMaxSpeed = 40, dynamicSpeedLimit = 20.0,
            alarm1Speed = 0, alarm2Speed = 25, alarm3Speed = 35
        ))
        publish(2, manufacturer = "Kingsong")
        val state = model.sessionState.value
        assertThat(state.speedLimit).isEqualTo(40.0)
        assertThat(state.wheelMaxSpeed).isEqualTo(40)
        assertThat(state.lastData?.dynamicSpeedLimit).isEqualTo(20.0)
        assertThat(state.alarm1Speed).isEqualTo(0)
        assertThat(state.alarm2Speed).isEqualTo(25)
        assertThat(state.alarm3Speed).isEqualTo(35)
        publish(3, manufacturer = "Kingsong", sample = data().copy(
            speedLimit = 50.0, wheelMaxSpeed = 50, dynamicSpeedLimit = 17.35
        ))
        assertThat(model.sessionState.value.wheelMaxSpeed).isEqualTo(50)
        assertThat(model.sessionState.value.lastData?.dynamicSpeedLimit).isEqualTo(17.35)
        model.javaClass.getDeclaredMethod("updateDisconnectedState").apply { isAccessible = true }
            .invoke(model)
        publish(4, manufacturer = "Kingsong")
        assertThat(model.sessionState.value.wheelMaxSpeed).isNull()
        assertThat(model.sessionState.value.lastData?.dynamicSpeedLimit).isNull()
    }

    @Test fun `callback burst keeps every lab record but only refreshes presentation once`() = runBlocking {
        val callback = slot<DataCallback>()
        every { client.setDataCallback(capture(callback)) } returns Unit
        model.javaClass.getDeclaredMethod("setupCallbacks", EucBleClient::class.java)
            .apply { isAccessible = true }.invoke(model, client)
        val device = EUCDevice(
            name = "KS-S22", address = "AA:BB:CC:DD:EE:FF", manufacturerId = 0, rssi = -50
        )
        model.javaClass.getDeclaredMethod("updateConnectedDevice", EUCDevice::class.java)
            .apply { isAccessible = true }.invoke(model, device)
        org.koin.core.context.GlobalContext.get().get<AppConfig>().enableBmsLabData = true
        packs = listOf(pack(1, listOf(4.1, 4.2), voltage = 84.0))
        val frames = model.bmsLabCapture.start { error("unexpected overflow") }
        shadowOf(Looper.getMainLooper()).idle()
        repeat(1000) { index ->
            callback.captured.onDataReceived(data(index.toLong()).copy(
                manufacturer = "Kingsong",
                speed = if (index == 20) 60.0 else 10.0,
                lightMode = if (index == 20) 2 else null,
            ))
        }
        assertThat(model.sessionState.value.lastData).isNull()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        assertThat(model.sessionState.value.lastData?.timestamp).isEqualTo(999)
        assertThat(model.sessionState.value.sessionTopSpeed).isEqualTo(60.0)
        assertThat(model.sessionState.value.lightMode).isEqualTo(2)
        verify(exactly = 1001) { client.getBMSData() }
        model.bmsLabCapture.stop()
        var count = 0
        for (frame in frames) {
            count++
            assertThat(frame.sequence).isEqualTo(count.toLong())
        }
        assertThat(count).isEqualTo(1000)
    }

    @Test fun `disconnect and reset drop carried packs and next wheel cannot resurrect combined cells`() {
        packs = listOf(pack(0, listOf(4.1, 4.2)), pack(1, listOf(3.7, 3.8)))
        publish()
        model.javaClass.getDeclaredMethod("updateDisconnectedState").apply { isAccessible = true }
            .invoke(model)
        assertThat(model.bmsDisplay.value.hasDetails).isFalse()
        assertThat(model.bmsDisplay.value.voltage).isEqualTo(0.0)
        packs = null
        publish(2)
        assertThat(model.bmsDisplay.value.hasDetails).isFalse()
        assertThat(model.bmsDisplay.value.voltage).isEqualTo(100.0)
        packs = listOf(pack(0, listOf(4.0, 4.1)))
        publish(3)
        model.resetBmsData()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(model.bmsDisplay.value.hasDetails).isFalse()
    }

    @Test fun `one based decoders retain battery two when only its partial packet arrives`() {
        packs = listOf(pack(1, listOf(4.1, 4.2)), pack(2, listOf(3.7, 3.8)))
        publish(manufacturer = "Kingsong")
        val captured = model.bmsDisplay.value
        packs = listOf(pack(2, listOf(3.9)))
        publish(2, "Kingsong")
        val next = model.bmsDisplay.value
        assertThat(next.packs[0]).isEqualTo(captured.packs[0])
        assertThat(next.packs[1].cells.take(2)).containsExactly(3.9, 3.8).inOrder()
        assertThat(next.packs[1].cellNum).isEqualTo(2)
        assertThat(captured.packs[1].cells.take(2)).containsExactly(3.7, 3.8).inOrder()
    }

    @Test fun `partial metadata retains same wheel packs but a newly identified wheel clears both`() {
        packs = listOf(pack(0, listOf(4.1, 4.2)), pack(1, listOf(3.7, 3.8)))
        publish()
        packs = null
        publish(2, wheelModel = "")
        assertThat(model.bmsDisplay.value.packs[0].cellNum).isEqualTo(2)
        assertThat(model.bmsDisplay.value.packs[1].cellNum).isEqualTo(2)
        publish(3, wheelModel = "Blitz")
        assertThat(model.bmsDisplay.value.hasDetails).isFalse()
        assertThat(model.bmsDisplay.value.packs).isEmpty()
    }

    @Test fun `missing telemetry model does not replace a detailed model specific presentation`() {
        packs = listOf(pack(1, listOf(4.1, 4.2)), pack(2, listOf(3.7, 3.8)))
        publish(manufacturer = "Kingsong", wheelModel = "KS-S22")
        val first = model.bmsDisplay.value
        packs = null
        publish(2, manufacturer = "Kingsong", wheelModel = "")
        val partial = model.bmsDisplay.value
        assertThat(partial.model).isEqualTo("KS-S22")
        assertThat(BmsMapper.fields(partial)).isEqualTo(BmsMapper.fields(first))
        assertThat(partial.packs[0]).isEqualTo(first.packs[0])
        assertThat(partial.packs[1]).isEqualTo(first.packs[1])
    }

    @Test fun `known single V14 logical pack remains usable when per pack API is temporarily unavailable`() {
        packs = listOf(pack(1, List(32) { 4.1 }, voltage = 131.2))
        publish(manufacturer = "Inmotion", wheelModel = "V14")
        val first = model.bmsDisplay.value
        packs = null
        publish(2, manufacturer = "Inmotion", wheelModel = "V14")
        val partial = model.bmsDisplay.value
        assertThat(partial.packs[0]).isEqualTo(first.packs[0])
        assertThat(partial.packs[0].cellNum).isEqualTo(32)
        assertThat(partial.packs).hasSize(1)
        val presentation = BmsMapper.present(partial)
        assertThat(presentation.packNumbers.size > 1).isFalse()
        assertThat(presentation.rows.single { it.label == R.string.bmsVoltage }.values[0]).isEqualTo("131.20 V")
    }

    @Test fun `Inmotion V9 sparse pack snapshots refresh into independent cell displays`() {
        packs = listOf(pack(1, null), pack(2, null))
        publish(manufacturer = "Inmotion", wheelModel = "V9")
        val initial = BmsMapper.present(model.bmsDisplay.value)
        assertThat(initial.packNumbers).containsExactly(1)
        assertThat(initial.rows.map { it.label }).doesNotContain(R.string.bmsCell1)

        packs = listOf(
            pack(1, null, voltage = 76.89, firmwareVersion = "0.0.14"),
            pack(2, null, voltage = 76.88, firmwareVersion = "0.0.14")
        )
        publish(2, "Inmotion", "V9")
        val summary = BmsMapper.present(model.bmsDisplay.value)
        assertThat(summary.packNumbers).containsExactly(1, 2).inOrder()
        assertThat(summary.rows.single { it.label == R.string.bmsVoltage }.values)
            .containsExactly("76.89 V", "76.88 V").inOrder()
        assertThat(summary.rows.single { it.label == R.string.bmsFw }.values)
            .containsExactly("0.0.14", "0.0.14").inOrder()
        assertThat(summary.rows.map { it.label }).doesNotContain(R.string.bmsCell1)

        packs = listOf(
            pack(1, List(20) { if (it == 0) 3.837 else 3.851 }),
            pack(2, null)
        )
        publish(3, "Inmotion", "V9")
        val partial = BmsMapper.present(model.bmsDisplay.value)
        assertThat(partial.rows.single { it.label == R.string.bmsCell1 }.values)
            .containsExactly("3.837 V ", "").inOrder()
        assertThat(partial.rows.single { it.label == R.string.bmsAvgCell }.values[1]).isEmpty()

        packs = listOf(pack(2, List(20) { if (it == 0) 3.850 else 3.837 }))
        publish(4, "Inmotion", "V9")
        val complete = BmsMapper.present(model.bmsDisplay.value)
        assertThat(complete.rows.single { it.label == R.string.bmsCell1 }.values)
            .containsExactly("3.837 V ", "3.850 V ").inOrder()
        assertThat(complete.rows.single { it.label == R.string.bmsCell20 }.values)
            .containsExactly("3.851 V ", "3.837 V ").inOrder()
        assertThat(complete.rows.map { it.label }).doesNotContain(R.string.bmsCell21)
        packs = null
        publish(5, "Inmotion", "V9")
        assertThat(BmsMapper.present(model.bmsDisplay.value)).isEqualTo(complete)
    }

    @Test fun `actual ExtremeBull manufacturer maps zero based packs independently`() {
        packs = listOf(pack(0, listOf(4.1, 4.2), voltage = 100.1), pack(1, listOf(3.7, 3.8), voltage = 99.2))
        publish(manufacturer = "ExtremeBull")
        val snapshot = model.bmsDisplay.value
        assertThat(snapshot.wheelType).isEqualTo(io.github.tuxwheel.utils.Constants.WHEEL_TYPE.GOTWAY)
        assertThat(snapshot.packs[0].cells.take(2)).containsExactly(4.1, 4.2).inOrder()
        assertThat(snapshot.packs[1].cells.take(2)).containsExactly(3.7, 3.8).inOrder()
        assertThat(snapshot.packs[0].fields[R.string.bmsVoltage]).isEqualTo("100.10 V")
        assertThat(snapshot.packs[1].fields[R.string.bmsVoltage]).isEqualTo("99.20 V")
    }

    @Test fun `four Gotway groups retain identity across out of order partial updates and reset`() {
        packs = listOf(pack(3, null, voltage = 83.4, temps = listOf(29.0, 26.0)))
        publish()
        val summary = BmsMapper.present(model.bmsDisplay.value)
        assertThat(summary.packNumbers).containsExactly(4)
        assertThat(summary.rows.single { it.label == R.string.bmsVoltage }.values).containsExactly("83.40 V")
        assertThat(summary.rows.map { it.label }).doesNotContain(R.string.bmsCell1)
        assertThat(summary.rows.map { it.label }).doesNotContain(R.string.bmsCurrent)

        packs = (0..3).reversed().map { index ->
            pack(index, List(20) { 4.0 + index * 0.01 + it * 0.001 },
                voltage = 83.8 - index * 0.1, current = -index.toDouble(),
                temps = listOf(20.0 + index, 30.0 + index))
        }
        publish(2)
        val snapshot = model.bmsDisplay.value
        val presentation = BmsMapper.present(snapshot)
        assertThat(presentation.packNumbers).containsExactly(1, 2, 3, 4).inOrder()
        assertThat(presentation.rows.single { it.label == R.string.bmsCell1 }.values)
            .containsExactly("4.000 V ", "4.010 V ", "4.020 V ", "4.030 V ").inOrder()
        assertThat(presentation.rows.single { it.label == R.string.bmsTemp2 }.values)
            .containsExactly("30.0°C", "31.0°C", "32.0°C", "33.0°C").inOrder()
        assertThat(presentation.rows.map { it.label }).doesNotContain(R.string.bmsSemiVoltage1)
        assertThat(presentation.rows.map { it.label }).doesNotContain(R.string.bmsTemp3)
        assertThat(presentation.rows.map { it.label }).doesNotContain(R.string.bmsCell21)

        packs = listOf(pack(2, null, voltage = 82.0))
        publish(3)
        val partial = model.bmsDisplay.value
        assertThat(partial.packs[0]).isEqualTo(snapshot.packs[0])
        assertThat(partial.packs[2].fields[R.string.bmsVoltage]).isEqualTo("82.00 V")
        assertThat(partial.packs[2].cells).isEqualTo(snapshot.packs[2].cells)
        assertThat(partial.packs[3]).isEqualTo(snapshot.packs[3])
        model.resetBmsData()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(model.bmsDisplay.value.packs).isEmpty()
    }

    @Test fun `Gotway groups do not substitute wheel telemetry for missing group readings`() {
        packs = listOf(pack(1, listOf(4.1), temps = listOf(22.0)), pack(3, null, voltage = 83.4))
        publish()
        val presentation = BmsMapper.present(model.bmsDisplay.value)
        assertThat(presentation.packNumbers).containsExactly(2, 4).inOrder()
        assertThat(presentation.rows.single { it.label == R.string.bmsVoltage }.values)
            .containsExactly("", "83.40 V").inOrder()
        assertThat(presentation.rows.single { it.label == R.string.bmsTemp1 }.values)
            .containsExactly("22.0°C", "").inOrder()
        assertThat(presentation.rows.single { it.label == R.string.bmsCell1 }.values)
            .containsExactly("4.100 V ", "").inOrder()
    }

    @Test fun `per pack serial number and firmware map independently and survive partial snapshots`() {
        packs = listOf(
            pack(1, null, serialNumber = "P6-PACK-1", firmwareVersion = "2.2.76"),
            pack(2, null, serialNumber = "P6-PACK-2", firmwareVersion = "2.2.77")
        )
        publish(manufacturer = "Inmotion", wheelModel = "P6")

        val first = model.bmsDisplay.value
        assertThat(first.packs[0].fields[R.string.bmsSn]).isEqualTo("P6-PACK-1")
        assertThat(first.packs[0].fields[R.string.bmsFw]).isEqualTo("2.2.76")
        assertThat(first.packs[1].fields[R.string.bmsSn]).isEqualTo("P6-PACK-2")
        assertThat(first.packs[1].fields[R.string.bmsFw]).isEqualTo("2.2.77")

        packs = listOf(pack(1, null), pack(2, null, serialNumber = ""))
        publish(2, manufacturer = "Inmotion", wheelModel = "P6")

        val partial = model.bmsDisplay.value
        assertThat(partial.packs[0].fields[R.string.bmsSn]).isEqualTo("P6-PACK-1")
        assertThat(partial.packs[0].fields[R.string.bmsFw]).isEqualTo("2.2.76")
        assertThat(partial.packs[1].fields[R.string.bmsSn]).isEqualTo("P6-PACK-2")
        assertThat(partial.packs[1].fields[R.string.bmsFw]).isEqualTo("2.2.77")
    }

    @Test fun `never supplied fields refresh telemetry while supplied fields survive partial packets and reset independently`() {
        packs = listOf(
            pack(1, List(16) { 4.1 }, current = 4.5, temps = listOf(41.0)),
            pack(2, List(16) { 3.8 }, voltage = 99.0, temps = listOf(51.0, 52.0, 53.0, 54.0, 55.0, 56.0))
        )
        publish(manufacturer = "Leaperkim", wheelModel = "Lynx")
        val first = model.bmsDisplay.value
        assertThat(first.packs[0].fields[R.string.bmsVoltage]).isEqualTo("100.00 V")
        assertThat(first.packs[0].fields[R.string.bmsTemp2]).isEqualTo("35.0°C")
        assertThat(first.packs[1].fields[R.string.bmsCurrent]).isEqualTo("-2.00 A")
        packs = listOf(pack(1, null))
        publish(2, "Leaperkim", "Lynx",
            data(2).copy(voltage = 101.0, current = -3.0, temperature = 26.0, motorTemperature = 36.0))
        val partial = model.bmsDisplay.value
        assertThat(partial.packs[0].fields[R.string.bmsVoltage]).isEqualTo("101.00 V")
        assertThat(partial.packs[0].fields[R.string.bmsCurrent]).isEqualTo("4.50 A")
        assertThat(partial.packs[0].fields[R.string.bmsTemp1]).isEqualTo("41.0°C")
        assertThat(partial.packs[0].fields[R.string.bmsTemp2]).isEqualTo("36.0°C")
        assertThat(partial.packs[1].fields[R.string.bmsVoltage]).isEqualTo("99.00 V")
        assertThat(partial.packs[1].fields[R.string.bmsCurrent]).isEqualTo("-3.00 A")
        assertThat(partial.packs[1].fields[R.string.bmsTemp6]).isEqualTo("56.0°C")
        packs = null
        publish(3, "Leaperkim", "Lynx",
            data(3).copy(voltage = 102.0, current = -4.0, temperature = 27.0, motorTemperature = 37.0))
        val absent = model.bmsDisplay.value
        assertThat(absent.packs[0].fields[R.string.bmsVoltage]).isEqualTo("102.00 V")
        assertThat(absent.packs[0].fields[R.string.bmsCurrent]).isEqualTo("4.50 A")
        assertThat(absent.packs[0].fields[R.string.bmsTemp1]).isEqualTo("41.0°C")
        assertThat(absent.packs[0].fields[R.string.bmsTemp2]).isEqualTo("37.0°C")
        assertThat(absent.packs[1].fields[R.string.bmsVoltage]).isEqualTo("99.00 V")
        assertThat(absent.packs[1].fields[R.string.bmsCurrent]).isEqualTo("-4.00 A")
        assertThat(absent.packs[1].fields[R.string.bmsTemp6]).isEqualTo("56.0°C")
        model.resetBmsData()
        shadowOf(Looper.getMainLooper()).idle()
        packs = listOf(pack(1, List(16) { 4.0 }), pack(2, List(16) { 3.9 }))
        publish(4, "Leaperkim", "Lynx",
            data(4).copy(voltage = 103.0, current = -5.0, temperature = 28.0, motorTemperature = 38.0))
        val reset = model.bmsDisplay.value
        listOf(reset.packs[0], reset.packs[1]).forEach {
            assertThat(it.fields[R.string.bmsVoltage]).isEqualTo("103.00 V")
            assertThat(it.fields[R.string.bmsCurrent]).isEqualTo("-5.00 A")
            assertThat(it.fields[R.string.bmsTemp1]).isEqualTo("28.0°C")
            assertThat(it.fields[R.string.bmsTemp2]).isEqualTo("38.0°C")
            assertThat(it.fields[R.string.bmsTemp6]).isEqualTo("0.0°C")
        }
    }

    @Test fun `empty API snapshots publish immediately without clearing UI partial carryforward`() {
        val emissions = mutableListOf<List<BMSData>>()
        val collector = model.viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            model.bmsSnapshots.collect { emissions += it }
        }
        try {
            val cells = mutableListOf(4.1, 4.2)
            packs = listOf(pack(0, cells))
            publish()
            val copied = model.bmsSnapshots.replayCache.single()
            cells[0] = 1.0
            assertThat(copied.single().cellVoltages).containsExactly(4.1, 4.2).inOrder()
            packs = emptyList()
            publish(2)
            assertThat(model.bmsSnapshots.replayCache.single()).isEmpty()
            assertThat(model.bmsDisplay.value.packs[0].cellNum).isEqualTo(2)
            shadowOf(Looper.getMainLooper()).idle()
            assertThat(emissions.last()).isEmpty()
            assertThat(emissions).contains(copied)
        } finally {
            collector.cancel()
        }
    }

    @Test fun `disconnect reset connection and wheel change invalidate logging replay before next telemetry`() {
        packs = listOf(pack(0, listOf(4.1, 4.2)))
        publish()
        model.javaClass.getDeclaredMethod("updateDisconnectedState").apply { isAccessible = true }
            .invoke(model)
        assertThat(model.bmsSnapshots.replayCache.single()).isEmpty()
        publish(2)
        model.resetBmsData()
        shadowOf(Looper.getMainLooper()).idle()
        assertThat(model.bmsSnapshots.replayCache.single()).isEmpty()
        publish(3)
        model.javaClass.getDeclaredMethod("updateConnectedDevice", io.github.tritbool.euc.ble.models.EUCDevice::class.java)
            .apply { isAccessible = true }.invoke(model, null)
        assertThat(model.bmsSnapshots.replayCache.single()).isEmpty()
        publish(4)
        packs = null
        publish(5, wheelModel = "Blitz")
        assertThat(model.bmsSnapshots.replayCache.single()).isEmpty()
    }

    @Test fun `logging reads immediate replay not stale asynchronously collected packs`() {
        org.koin.core.context.loadKoinModules(module { single { model } })
        org.koin.core.context.GlobalContext.get().get<AppConfig>().enableBmsData = true
        val service = LoggingService()
        val file = mockk<FileUtil>(relaxed = true)
        service.javaClass.getDeclaredField("bmsFileUtil").apply { isAccessible = true }.set(service, file)
        val write = service.javaClass.getDeclaredMethod("updateBmsFile").apply { isAccessible = true }
        packs = listOf(pack(0, listOf(4.1, 4.2), voltage = 100.0))
        publish()
        write.invoke(service)
        verify(exactly = 1) { file.writeLine(any()) }
        clearMocks(file, answers = false, recordedCalls = true)
        packs = emptyList()
        publish(2)
        write.invoke(service)
        verify(exactly = 0) { file.writeLine(any()) }
        packs = listOf(pack(0, listOf(3.8, 3.9), voltage = 99.0))
        publish(3)
        model.resetBmsData()
        shadowOf(Looper.getMainLooper()).idle()
        write.invoke(service)
        verify(exactly = 0) { file.writeLine(any()) }
    }

    @Test fun `BMS CSV writes every Gotway group at the configured interval`() {
        org.koin.core.context.loadKoinModules(module { single { model } })
        org.koin.core.context.GlobalContext.get().get<AppConfig>().enableBmsData = true
        val service = LoggingService()
        val file = mockk<FileUtil>(relaxed = true)
        val lines = mutableListOf<String>()
        every { file.writeLine(any()) } answers { lines.add(firstArg()); Unit }
        service.javaClass.getDeclaredField("bmsFileUtil").apply { isAccessible = true }.set(service, file)
        val write = service.javaClass.getDeclaredMethod("updateBmsFile").apply { isAccessible = true }
        packs = (0..3).reversed().map { index ->
            pack(index, listOf(4.0 + index * 0.1, 4.01 + index * 0.1),
                voltage = 80.0 + index, current = if (index == 0) 0.0 else -index.toDouble(),
                temps = listOf(20.0 + index, 30.0 + index))
        }
        publish()
        write.invoke(service)
        assertThat(lines.map { it.substringAfter(';') }).containsExactly(
            "0;80.000;0.000;;;;;\"[20.00,30.00]\";\"[4.0000,4.0100]\"",
            "1;81.000;-1.000;;;;;\"[21.00,31.00]\";\"[4.1000,4.1100]\"",
            "2;82.000;-2.000;;;;;\"[22.00,32.00]\";\"[4.2000,4.2100]\"",
            "3;83.000;-3.000;;;;;\"[23.00,33.00]\";\"[4.3000,4.3100]\""
        ).inOrder()

        lines.clear()
        packs = packs!!.map { if (it.bmsIndex == 3) it.copy(voltage = 84.0) else it }
        publish(2)
        write.invoke(service)
        assertThat(lines).isEmpty()
        shadowOf(Looper.getMainLooper()).idleFor(5, java.util.concurrent.TimeUnit.SECONDS)
        write.invoke(service)
        assertThat(lines).hasSize(4)
        assertThat(lines.last().substringAfter(';')).startsWith("3;84.000;-3.000;")
    }
}
