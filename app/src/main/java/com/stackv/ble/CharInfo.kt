package com.stackv.ble

import android.bluetooth.BluetoothGattCharacteristic
import java.util.Locale
import java.util.UUID

/** GATT 特征 + 所属服务的轻量包装，便于在 UI 里展示与选择。 */
class CharInfo(
    val serviceUuid: UUID,
    val characteristic: BluetoothGattCharacteristic
) {
    val uuid: UUID get() = characteristic.uuid
    val props: Int get() = characteristic.properties

    val canRead: Boolean
        get() = (props and BluetoothGattCharacteristic.PROPERTY_READ) != 0
    val canWrite: Boolean
        get() = (props and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
    val canNotify: Boolean
        get() = (props and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
    val preferResponse: Boolean
        get() = (props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
    val onlyIndicate: Boolean
        get() = (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
                (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0

    fun propText(): String {
        val sb = StringBuilder()
        if (canRead) sb.append('R')
        if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) sb.append('W')
        if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) sb.append('w')
        if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) sb.append('N')
        if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) sb.append('I')
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    override fun toString(): String = "${propText()}  ${uuid}"
}

object Hex {
    fun encode(data: ByteArray): String {
        val sb = StringBuilder(data.size * 3)
        for (b in data) {
            sb.append(String.format(Locale.US, "%02X ", b.toInt() and 0xFF))
        }
        return sb.toString().trim()
    }

    fun ascii(data: ByteArray): String {
        val sb = StringBuilder()
        for (b in data) {
            val v = b.toInt() and 0xFF
            sb.append(if (v in 32..126) v.toChar() else '.')
        }
        return sb.toString()
    }

    /** 容忍空格、0x、逗号、换行的十六进制串。 */
    fun parse(text: String): ByteArray? {
        val clean = text.replace("0x", "", ignoreCase = true)
            .replace(Regex("[\\s,:\\-]"), "")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        if (!clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) return null
        return ByteArray(clean.length / 2) {
            clean.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
    }
}
