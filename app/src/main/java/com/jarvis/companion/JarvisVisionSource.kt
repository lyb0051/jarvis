package com.jarvis.companion

/**
 * 자비스가 보는 화면의 출처.
 *
 * 지금은 폰 카메라([PhoneCameraSource])만 있고, 나중에 스마트 안경이 영상 스트림을 보내면
 * [GlassesStreamSource]에 프레임을 밀어 넣기만 하면 같은 화면·같은 자비스 시야로 이어진다.
 */
interface JarvisVisionSource {
    /** 일기/디버그에 남길 이름. */
    val sourceName: String

    /** 최신 프레임 한 장을 자비스 시야 저장소에 올린다. thumbnail은 화면 변화 감지용. */
    fun publish(jpeg: ByteArray, thumbnail: IntArray? = null) {
        VisionFrameStore.update(jpeg, sourceName, thumbnail)
    }
}

/** 폰 카메라(CameraX)로 보는 화면. 캡처는 [PhoneCameraController]가 맡는다. */
class PhoneCameraSource : JarvisVisionSource {
    override val sourceName: String = "폰 카메라"
}

/**
 * 스마트 안경 영상 스트림 자리.
 *
 * 안경에서 프레임이 오면 [onFrameReceived]를 부르면 되고, 연결이 끊기면 [onDisconnected]를 부른다.
 * 나중에 안경 SDK/블루투스 스트림을 붙일 때 이 클래스 안만 채우면 된다.
 */
class GlassesStreamSource : JarvisVisionSource {
    override val sourceName: String = "안경"

    @Volatile
    var isConnected: Boolean = false
        private set

    fun onFrameReceived(jpeg: ByteArray) {
        isConnected = true
        publish(jpeg)
    }

    fun onDisconnected() {
        isConnected = false
    }
}
