package app.flipx

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Fujifilm Bluetooth LE: pairing, then asking the camera to start its Wi-Fi for remote shooting.
 * Sequence from openFuji (github.com/Renato-Silva/openFuji, recovered from Fujifilm's Camera Remote app),
 * UUIDs cross-checked with libfuji (github.com/petabyt/libfuji).
 * All calls block: run them on a background thread, one at a time.
 */
@SuppressLint("MissingPermission")
class Ble(private val ctx: Context, private val log: (String) -> Unit) : BluetoothGattCallback() {
    companion object {
        const val FUJI_COMPANY_ID = 0x04D8
        private fun u(s: String): UUID = UUID.fromString(s)
        private val CCCD = u("00002902-0000-1000-8000-00805f9b34fb")

        private val PAIRING_KEY = u("aba356eb-9633-4e60-b73f-f52516dbd671")
        private val DEVICE_NAME = u("85b9163e-62d1-49ff-a6f5-054b4630d4a1")
        private val BLE_PROTOCOL_VERSION = u("eb4166b0-9cca-445e-a4e4-75b3817fd57a")
        private val SECURE_STATUS = u("f557d96b-8284-4667-8793-b971c1deca2a")
        private val SECURE_PAIR_SERVICE = u("123d8f06-62a1-4935-9322-833c531ee225")

        private val SSID = u("bf6dc9cf-3606-4ec9-a4c8-d77576e93ea4")
        private val PASSPHRASE = u("e809256a-915c-4967-92e8-53b7d4cad213")

        /** Camera Wi-Fi state: 0 off, 1 connectable, 2 launching, 3 cancelled. */
        private val AP_STATE = u("a68e3f66-0fcc-4395-8d4c-aa980b5877fa")
        private val TRANSFER_STATE = u("bd17ba04-b76b-4892-a545-b73ba1f74dae")
        /** Becomes 1 when the camera wants the date/time. */
        private val DATE_SYNC_STATE = u("f9150137-5d40-4801-a8dc-f7fc5b01da50")
        private val STATE_AD06 = u("ad06c7b7-f41a-46f4-a29a-712055319122")
        private val STATE_049E = u("049ec406-ef75-4205-a390-08fe209c51f0")
        private val CURRENT_DATETIME = u("b9bfd37f-ccad-4d36-a1ee-018e792b3edf")

        private val SHUTTER = u("7fcf49c6-4ff0-4777-a03d-1a79166af7a8")
        private val FUNCTION_LAUNCH = u("600655e6-3637-42f1-8fb2-44efc5c63b13")
        private const val FUNCTION_REMOTE = 4

        /** Pairing key from the advertisement (company id stripped): flag byte, then the key at 1 or 5. */
        fun token(mfg: ByteArray?): ByteArray? {
            val flags = mfg?.firstOrNull()?.toInt() ?: return null
            if (flags and 2 == 0) return null
            val off = if (flags and 1 != 0) 5 else 1
            return if (mfg.size >= off + 4) mfg.copyOfRange(off, off + 4) else null
        }
    }

    private class Done(val status: Int, val value: ByteArray? = null)
    private val results = LinkedBlockingQueue<Done>()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile var connected = false; private set
    @Volatile private var apState = -1
    @Volatile private var timeAsked = false
    var wifiSsid = ""; private set
    var wifiPassword = ""; private set

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        if (gatt != null && g !== gatt) return // late news about a link already replaced
        connected = newState == BluetoothProfile.STATE_CONNECTED
        if (!connected) log("bluetooth disconnected (status $status)")
        results.put(Done(if (connected) 0 else -1))
    }
    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { results.put(Done(status)) }
    @Deprecated("old API, still called on Android 11")
    override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { results.put(Done(status, c.value)) }
    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { results.put(Done(status)) }
    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { results.put(Done(status)) }
    @Deprecated("old API, still called on Android 11")
    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        val v = c.value ?: ByteArray(0)
        log("camera says ${c.uuid.toString().take(8)} = ${v.joinToString(",")}")
        val first = v.firstOrNull()?.toInt() ?: return
        when (c.uuid) {
            AP_STATE -> apState = first
            DATE_SYNC_STATE -> if (first == 1) timeAsked = true
        }
    }

    private fun await(ms: Long = 8000): Done = results.poll(ms, TimeUnit.MILLISECONDS) ?: Done(-2)

    /** Finds a characteristic by UUID in any service (the camera's grouping differs between models). */
    private fun chr(c: UUID): BluetoothGattCharacteristic? =
        gatt?.services?.firstNotNullOfOrNull { it.getCharacteristic(c) }

    private fun read(c: UUID): ByteArray? {
        val ch = chr(c) ?: return null
        results.clear()
        if (gatt?.readCharacteristic(ch) != true) return null
        val d = await()
        return if (d.status == 0) d.value else null
    }

    @Suppress("DEPRECATION")
    private fun write(c: UUID, data: ByteArray): Boolean {
        val ch = chr(c) ?: run { log("camera has no ${c.toString().take(8)}"); return false }
        ch.value = data
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        results.clear()
        if (gatt?.writeCharacteristic(ch) != true) return false
        val ok = await().status == 0
        if (!ok) log("write ${c.toString().take(8)} failed")
        return ok
    }

    @Suppress("DEPRECATION")
    private fun subscribe(c: UUID) {
        val ch = chr(c) ?: return
        gatt?.setCharacteristicNotification(ch, true)
        val d = ch.getDescriptor(CCCD) ?: return
        val notify = ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        d.value = if (notify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        results.clear()
        if (gatt?.writeDescriptor(d) == true) await()
    }

    private fun bond(dev: BluetoothDevice) {
        if (dev.bondState == BluetoothDevice.BOND_BONDED) return
        log("creating bluetooth bond")
        val done = CountDownLatch(1)
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) != BluetoothDevice.BOND_BONDING) done.countDown()
            }
        }
        ctx.registerReceiver(rx, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        try {
            dev.createBond()
            done.await(60, TimeUnit.SECONDS)
        } finally { ctx.unregisterReceiver(rx) }
        if (dev.bondState != BluetoothDevice.BOND_BONDED) error("camera did not accept the Bluetooth bond")
    }

    /** Connects and registers with [token]: key, name, protocol version, state notifications, date/time. */
    fun connect(dev: BluetoothDevice, token: ByteArray, name: String, fresh: Boolean) {
        close()
        results.clear()
        apState = -1; timeAsked = false
        log("bluetooth connecting to ${dev.address}")
        gatt = dev.connectGatt(ctx, false, this, BluetoothDevice.TRANSPORT_LE)
        if (await(20_000).status != 0) error("camera not found over Bluetooth")
        results.clear()
        gatt!!.discoverServices()
        if (await(15_000).status != 0) error("Bluetooth service discovery failed")

        if (chr(PAIRING_KEY) != null) {
            // Key, name and version back to back: reading in between makes some cameras drop the link
            if (!write(PAIRING_KEY, token)) error("camera rejected this phone; hold the box to pair again")
        } else {
            log("secure pairing")
            if (fresh) bond(dev)
            val status = read(SECURE_STATUS) ?: error("camera has no pairing service")
            if (status.size == 4) { status[3] = 0x20; write(SECURE_STATUS, status) }
        }
        write(DEVICE_NAME, name.toByteArray().copyOf(minOf(name.length, 31) + 1)) // NUL-terminated
        write(BLE_PROTOCOL_VERSION, byteArrayOf(2, 0))

        for (c in listOf(TRANSFER_STATE, DATE_SYNC_STATE, STATE_AD06, STATE_049E)) subscribe(c)
        repeat(10) { if (!timeAsked) Thread.sleep(100) } // the camera usually asks for the time now
        sendTime()
        readWifi()
        log("bluetooth ready, camera Wi-Fi \"$wifiSsid\"${if (wifiPassword.isEmpty()) " (no password)" else ""}")
    }

    private fun readWifi() {
        wifiSsid = read(SSID)?.let { String(it).trimEnd('\u0000') } ?: ""
        wifiPassword = read(PASSPHRASE)?.let { String(it).trimEnd('\u0000') } ?: ""
    }

    private fun sendTime() {
        val c = Calendar.getInstance()
        val y = c.get(Calendar.YEAR)
        val ok = write(CURRENT_DATETIME, byteArrayOf((y and 0xff).toByte(), (y shr 8).toByte(),
            (c.get(Calendar.MONTH) + 1).toByte(), c.get(Calendar.DAY_OF_MONTH).toByte(),
            c.get(Calendar.HOUR_OF_DAY).toByte(), c.get(Calendar.MINUTE).toByte(), c.get(Calendar.SECOND).toByte()))
        log("sent date/time${if (timeAsked) " (camera asked)" else ""}: ${if (ok) "ok" else "failed"}")
    }

    /** Asks the camera to start remote mode and waits until its Wi-Fi is connectable. */
    fun startWifi() {
        subscribe(AP_STATE) // before the request, like Fujifilm's app
        apState = -1
        if (!write(FUNCTION_LAUNCH, byteArrayOf(FUNCTION_REMOTE.toByte(), 0))) error("camera refused remote mode")
        log("asked for remote mode")
        val until = System.currentTimeMillis() + 40_000
        var nextAsk = System.currentTimeMillis() + 8_000
        var last = -1
        while (true) {
            if (!connected) error("camera dropped Bluetooth while starting Wi-Fi")
            Thread.sleep(500)
            read(AP_STATE)?.firstOrNull()?.let { apState = it.toInt() } // poll too, in case notifications don't come
            if (apState != last) { log("camera Wi-Fi state $apState"); last = apState }
            when (apState) {
                1 -> break
                3 -> error("the camera cancelled remote mode (check its screen)")
            }
            // the X-T3 often ignores the first request after power-on or pairing; asking again works
            if (apState == 0 && System.currentTimeMillis() > nextAsk) {
                log("asking again for remote mode")
                write(FUNCTION_LAUNCH, byteArrayOf(FUNCTION_REMOTE.toByte(), 0))
                nextAsk = System.currentTimeMillis() + 8_000
            }
            if (System.currentTimeMillis() > until) error("the camera didn't start its Wi-Fi (state $apState)")
        }
        readWifi() // read after it is up, like the app
    }

    /** Fires the shutter like a Bluetooth remote: press, short hold, release (libfuji's commands). */
    fun shutter(): Boolean {
        val press = write(SHUTTER, byteArrayOf(1, 0)) && write(SHUTTER, byteArrayOf(2, 0))
        Thread.sleep(150)
        val release = write(SHUTTER, byteArrayOf(1, 0)) && write(SHUTTER, byteArrayOf(0, 0))
        return press && release
    }

    /** Lets go of the current link and returns how to close it, so a slow goodbye can't close the next link. */
    fun release(): () -> Unit {
        val g = gatt
        gatt = null
        connected = false
        return { g?.let { runCatching { it.disconnect(); it.close() } } }
    }

    fun close() = release()()
}
