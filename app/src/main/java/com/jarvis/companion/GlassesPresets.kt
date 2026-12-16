package com.jarvis.companion

import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 안경 탐색기 — 후보 명령 프리셋(부록 A-1/A-2 계산값, M89-S 실기 미확인).
 * 삭제/초기화/재시작/OTA 명령은 넣지 않는다.
 */
object GlassesPresets {

    const val EYEVUE_WRITE_UUID = "0000aa13-0000-1000-8000-00805f9b34fb"
    const val HEYCYAN_WRITE_UUID = "de5bf72a-d711-4e47-af26-65e3012a5dc7"

    private const val PREFS = "jarvis_glasses_presets"
    private const val KEY = "custom_presets"

    private val eyeVue: List<PresetCommand> = listOf(
        PresetCommand("ev_battery", "배터리 조회", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 17 00 17",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x17 · 응답 0x53/0x17 후보"),
        PresetCommand("ev_capacity", "저장 용량", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 16 00 16",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x16 · 저장 용량 조회"),
        PresetCommand("ev_devinfo", "기기 정보", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 55 00 55",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x55 · BT/카메라/디바이스 버전"),
        PresetCommand("ev_photo_thumb", "사진(썸네일)", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 22 30 52",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x22 payload 30 · 썸네일/AI용"),
        PresetCommand("ev_photo_hq", "사진(고화질)", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 22 31 53",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x22 payload 31 · 고화질 촬영"),
        PresetCommand("ev_video_start", "영상 시작", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 23 00 23",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x23 · 영상 녹화 시작"),
        PresetCommand("ev_video_stop", "영상 정지", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 24 00 24",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x24 · 영상 녹화 정지"),
        PresetCommand("ev_audio_start", "오디오 녹음 시작", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 34 01 35",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x34 payload 01"),
        PresetCommand("ev_audio_stop", "오디오 녹음 정지", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 34 00 34",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x34 payload 00"),
        PresetCommand("ev_wifi_ap", "Wi-Fi 정보(AP)", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 39 30 69",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x39 payload 30 · SSID 응답 0x25 후보"),
        PresetCommand("ev_media_count", "미디어 개수", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 40 00 40",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x40 · 사진/영상/녹음 개수"),
        PresetCommand("ev_status", "기기 상태", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 48 00 48",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x48 · 상태 조회"),
        PresetCommand("ev_customer", "고객 코드", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 64 00 64",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x64 · 프로젝트/고객 코드"),
        PresetCommand("ev_supported", "지원 기능", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 95 00 95",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x95 · 32비트 지원 기능 비트마스크"),
        PresetCommand("ev_voice_status", "음성 비서 상태", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 71 00 71",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x71 · 음성 비서 상태 조회"),
        PresetCommand("ev_voice_stream", "음성 스트림 시작", "eyevue", EYEVUE_WRITE_UUID, "AB 55 00 03 57 00 57",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x57 · 안경 마이크 Opus 스트림 시작")
    )

    private val heyCyan: List<PresetCommand> = listOf(
        PresetCommand("hc_battery", "배터리 조회", "heycyan", HEYCYAN_WRITE_UUID, "BC 42 00 00 FF FF",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x42 · 응답 [percent, charging] 후보"),
        PresetCommand("hc_devinfo", "기기 정보", "heycyan", HEYCYAN_WRITE_UUID, "BC 43 00 00 FF FF",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x43 · 펌웨어/하드웨어 버전"),
        PresetCommand("hc_photo", "사진 촬영", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 10 50 02 01 01",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 01 · 사진 촬영"),
        PresetCommand("hc_video_start", "영상 시작", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 50 51 02 01 02",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 02 · 영상 시작"),
        PresetCommand("hc_video_stop", "영상 정지", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 91 91 02 01 03",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 03 · 영상 정지"),
        PresetCommand("hc_wifi_start", "Wi-Fi 전송 시작", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 D0 53 02 01 04",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 04 · Wi-Fi 전송(P2P)"),
        PresetCommand("hc_wifi_stop", "Wi-Fi 전송 중지", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 11 96 02 01 09",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 09 · 전송 중지"),
        PresetCommand("hc_audio_start", "오디오 녹음 시작", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 D0 56 02 01 08",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 08 · 오디오 녹음 시작"),
        PresetCommand("hc_audio_stop", "오디오 녹음 정지", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 D1 95 02 01 0C",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 0C · 오디오 녹음 정지"),
        PresetCommand("hc_media_count", "미디어 개수", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 02 00 01 13 02 04",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 · 사진/영상/녹음 개수"),
        PresetCommand("hc_find", "기기 찾기", "heycyan", HEYCYAN_WRITE_UUID, "BC 41 03 00 10 55 02 01 0D",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x41 mode 0D · 삐 + 플래시"),
        PresetCommand("hc_heartbeat", "하트비트", "heycyan", HEYCYAN_WRITE_UUID, "BC 45 00 00 FF FF",
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT, "cmd 0x45 · keep-alive")
    )

    fun presetsForFamily(family: String?): List<PresetCommand> = when (family) {
        "eyevue" -> eyeVue
        "heycyan" -> heyCyan
        else -> emptyList()
    }

    fun allCandidatePresets(): List<PresetCommand> = eyeVue + heyCyan

    fun loadCustom(context: Context): List<PresetCommand> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<PresetCommand>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    PresetCommand(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        family = o.optString("family", "custom"),
                        charUuid = o.optString("charUuid"),
                        hex = o.optString("hex"),
                        writeType = o.optInt("writeType", BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT),
                        description = o.optString("description", "내 프리셋"),
                        unverified = false
                    )
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveCustom(context: Context, list: List<PresetCommand>) {
        val arr = JSONArray()
        for (p in list) {
            val o = JSONObject()
            o.put("id", p.id)
            o.put("name", p.name)
            o.put("family", p.family)
            o.put("charUuid", p.charUuid)
            o.put("hex", p.hex)
            o.put("writeType", p.writeType)
            o.put("description", p.description)
            arr.put(o)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).apply()
    }

    fun addCustom(context: Context, preset: PresetCommand) {
        val list = loadCustom(context).toMutableList()
        list.add(preset)
        saveCustom(context, list)
    }

    fun removeCustom(context: Context, id: String) {
        val list = loadCustom(context).filterNot { it.id == id }
        saveCustom(context, list)
    }
}
