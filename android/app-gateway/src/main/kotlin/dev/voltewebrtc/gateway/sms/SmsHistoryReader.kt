package dev.voltewebrtc.gateway.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import androidx.core.content.ContextCompat
import dev.voltewebrtc.core.protocol.CallDirection
import dev.voltewebrtc.core.protocol.SmsHistoryItem

/**
 * Reads existing inbox & sent SMS messages from the Galaxy A51's content://sms provider
 * so the Xiaomi 14T Pro client can backfill prior SMS threads on demand.
 */
class SmsHistoryReader(private val appContext: Context) {
    fun hasPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_SMS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun readRecent(limit: Int = 300, sinceTimestampMs: Long = 0L): List<SmsHistoryItem> {
        if (!hasPermission()) return emptyList()
        val cappedLimit = limit.coerceIn(1, MAX_SYNC_LIMIT)

        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.SUBSCRIPTION_ID,
        )
        val selection = if (sinceTimestampMs > 0L) {
            "(${Telephony.Sms.TYPE} = ? OR ${Telephony.Sms.TYPE} = ?) AND ${Telephony.Sms.DATE} >= ?"
        } else {
            "${Telephony.Sms.TYPE} = ? OR ${Telephony.Sms.TYPE} = ?"
        }
        val selectionArgs = if (sinceTimestampMs > 0L) {
            arrayOf(
                Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
                sinceTimestampMs.toString(),
            )
        } else {
            arrayOf(
                Telephony.Sms.MESSAGE_TYPE_INBOX.toString(),
                Telephony.Sms.MESSAGE_TYPE_SENT.toString(),
            )
        }

        val items = mutableListOf<SmsHistoryItem>()
        runCatching {
            appContext.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${Telephony.Sms.DATE} DESC",
            )?.use { cursor ->
                val idxId = cursor.getColumnIndex(Telephony.Sms._ID)
                val idxAddr = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val idxBody = cursor.getColumnIndex(Telephony.Sms.BODY)
                val idxDate = cursor.getColumnIndex(Telephony.Sms.DATE)
                val idxType = cursor.getColumnIndex(Telephony.Sms.TYPE)
                val idxRead = cursor.getColumnIndex(Telephony.Sms.READ)
                val idxSub = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)

                while (cursor.moveToNext() && items.size < cappedLimit) {
                    val id = if (idxId >= 0) cursor.getLong(idxId) else continue
                    val address = if (idxAddr >= 0) cursor.getString(idxAddr).orEmpty().trim() else ""
                    val body = if (idxBody >= 0) cursor.getString(idxBody).orEmpty() else ""
                    if (address.isEmpty() || body.isEmpty()) continue
                    val date = if (idxDate >= 0) cursor.getLong(idxDate) else 0L
                    val type = if (idxType >= 0) cursor.getInt(idxType) else Telephony.Sms.MESSAGE_TYPE_INBOX
                    val read = if (idxRead >= 0) cursor.getInt(idxRead) != 0 else true
                    val subId = if (idxSub >= 0) cursor.getInt(idxSub) else -1
                    val direction = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) {
                        CallDirection.OUTGOING
                    } else {
                        CallDirection.INCOMING
                    }
                    items.add(
                        SmsHistoryItem(
                            gatewaySmsId = id,
                            address = address,
                            body = body,
                            direction = direction,
                            timestampMs = date,
                            subId = subId,
                            read = read,
                        ),
                    )
                }
            }
        }
        return items.reversed()
    }

    companion object {
        const val MAX_SYNC_LIMIT = 500
    }
}
