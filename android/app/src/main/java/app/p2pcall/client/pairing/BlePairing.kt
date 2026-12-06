package app.p2pcall.client.pairing

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import app.p2pcall.client.crypto.Crypto
import app.p2pcall.client.crypto.Identity
import app.p2pcall.client.data.Pairing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.util.UUID

sealed class PairState {
    data object Idle : PairState()
    data object Advertising : PairState()
    data class Confirm(val code: String, val peerName: String) : PairState()
    data object Registering : PairState()
    data object Done : PairState()
    data class Error(val message: String) : PairState()
}

/**
 * Bluetooth LE による初回ペアリング(docs/PROTOCOL.md 2章)。Pixel 側は GATT サーバー。
 * BLE で見つかっただけでは登録しない。両端末に同じ 6 桁が出て、利用者が「同じ」を押した時だけ登録する。
 */
@SuppressLint("MissingPermission") // 権限は画面側で確認してから start() を呼ぶ
class BlePairing(private val ctx: Context, private val myName: String) {
    private val _state = MutableStateFlow<PairState>(PairState.Idle)
    val state: StateFlow<PairState> = _state

    private val bt = ctx.getSystemService(BluetoothManager::class.java)
    private var server: BluetoothGattServer? = null
    private var eph: KeyPair = Crypto.newEphemeral()
    private val nonce = Crypto.random(16)
    private val myHello: ByteArray by lazy {
        JSONObject()
            .put("v", 1).put("role", "client").put("name", myName)
            .put("signPub", Identity.signPub())
            .put("ephPub", Crypto.b64u(Crypto.rawPublic(eph.public as ECPublicKey)))
            .put("nonce", Crypto.b64u(nonce))
            .toString().toByteArray()
    }
    private val writeBuf = mutableMapOf<String, ByteArrayOutputStream>()
    private var adminHello: JSONObject? = null

    fun start() {
        val adapter = bt.adapter
        if (adapter == null || !adapter.isEnabled) {
            _state.value = PairState.Error("Bluetooth をオンにしてください")
            return
        }
        val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(BluetoothGattCharacteristic(CH_CLIENT_HELLO, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ))
        svc.addCharacteristic(BluetoothGattCharacteristic(CH_ADMIN_HELLO, BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
        server = bt.openGattServer(ctx, gattCallback)?.also { it.addService(svc) }
        adapter.bluetoothLeAdvertiser?.startAdvertising(
            AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(0)
                .build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).setIncludeDeviceName(false).build(),
            advCallback,
        ) ?: run { _state.value = PairState.Error("この端末は Bluetooth の発信に対応していません") }
        if (_state.value !is PairState.Error) _state.value = PairState.Advertising
    }

    fun stop() {
        runCatching { bt.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCallback) }
        runCatching { server?.close() }
        server = null
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            _state.value = PairState.Error("Bluetooth の発信を開始できません(コード $errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, c: BluetoothGattCharacteristic) {
            if (c.uuid != CH_CLIENT_HELLO || offset > myHello.size) {
                server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, myHello.copyOfRange(offset, myHello.size))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (c.uuid != CH_ADMIN_HELLO) {
                if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                return
            }
            val buf = writeBuf.getOrPut(device.address) { ByteArrayOutputStream() }
            if (!preparedWrite) buf.reset()
            buf.write(value)
            if (responseNeeded) server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            if (!preparedWrite) onAdminHello(buf.toByteArray())
        }

        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            val buf = writeBuf.remove(device.address)
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (execute && buf != null) onAdminHello(buf.toByteArray())
        }
    }

    private fun onAdminHello(bytes: ByteArray) {
        val h = runCatching { JSONObject(String(bytes)) }.getOrNull()
        if (h == null || h.optString("role") != "admin" || h.optInt("v") != 1) {
            _state.value = PairState.Error("相手の情報を読み取れませんでした。もう一度やり直してください")
            return
        }
        adminHello = h
        _state.value = PairState.Confirm(Crypto.sas(transcript(h)), h.optString("name"))
    }

    private fun transcript(h: JSONObject): ByteArray = Crypto.transcript(
        Crypto.unb64u(h.getString("signPub")), Crypto.unb64u(h.getString("ephPub")), Crypto.unb64u(h.getString("nonce")),
        Identity.signPubRaw(), Crypto.rawPublic(eph.public as ECPublicKey), nonce,
    )

    /** 利用者が「同じ番号」を押した: 鍵を導出してサーバーに登録する */
    suspend fun confirm(): Pairing? {
        val h = adminHello ?: return null
        stop()
        _state.value = PairState.Registering
        return withContext(Dispatchers.IO) {
            runCatching {
                val t = transcript(h)
                val key = Crypto.sharedKey(Crypto.ecdh(eph, Crypto.unb64u(h.getString("ephPub"))), t)
                val pairId = Crypto.pairId(t)
                val server = h.getString("server").trimEnd('/')
                val peerPub = h.getString("signPub")
                register(server, pairId, peerPub)
                _state.value = PairState.Done
                Pairing(pairId, server, h.optString("name"), peerPub, key)
            }.getOrElse {
                _state.value = PairState.Error("登録に失敗しました: ${it.message}")
                null
            }
        }
    }

    fun reject() {
        stop()
        _state.value = PairState.Error("番号が違うため中止しました")
    }

    private fun register(server: String, pairId: String, peerPub: String) {
        val body = JSONObject()
            .put("pairId", pairId).put("role", "client")
            .put("signPub", Identity.signPub()).put("peerSignPub", peerPub)
            .put("sig", Identity.sign("p2pcall-register:$pairId:client:$peerPub"))
        val req = Request.Builder().url("$server/api/register")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        OkHttpClient().newCall(req).execute().use { res ->
            if (!res.isSuccessful) error("サーバー応答 ${res.code}")
        }
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("6b3f0001-8f2a-4c1e-9a77-2f0c5e1a0001")
        val CH_CLIENT_HELLO: UUID = UUID.fromString("6b3f0002-8f2a-4c1e-9a77-2f0c5e1a0001")
        val CH_ADMIN_HELLO: UUID = UUID.fromString("6b3f0003-8f2a-4c1e-9a77-2f0c5e1a0001")
    }
}
