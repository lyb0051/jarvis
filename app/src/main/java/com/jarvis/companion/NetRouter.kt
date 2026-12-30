package com.jarvis.companion

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * 0.5.2: 안경 실시간 영상(RTSP/MediaPlayer)은 안경 Wi-Fi(P2P/안경 AP)로만 나가야 한다.
 * 그런데 프로세스를 그 네트워크에 묶어 두면 제미나이 호출·받아쓰기(Gemini Live WebSocket)처럼
 * 인터넷을 쓰는 기존 기능이 끊긴다.
 *
 * 그래서 MediaPlayer가 RTSP 연결·RTP 소켓을 여는 짧은 순간에만 프로세스를 안경 네트워크에 묶고,
 * 첫 화면 프레임이 들어오면(=소켓이 이미 안경 네트워크에 묶인 뒤) 곧바로 기본(인터넷) 네트워크로 되돌린다.
 * 안경 IP로 보내는 HTTP(로컬 IP라 DNS 불필요)는 Network.openConnection으로 그 네트워크에만 보낸다.
 */
object NetRouter {

    @Volatile
    private var boundNetwork: Network? = null

    @Volatile
    var boundToGlasses: Boolean = false
        private set

    /** 프로세스 전체 트래픽을 안경 네트워크에 잠시 묶는다. */
    fun bindToGlasses(context: Context, network: Network) {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        try {
            cm.bindProcessToNetwork(network)
            boundNetwork = network
            boundToGlasses = true
        } catch (_: Exception) {
        }
    }

    /** 기본 네트워크(인터넷)로 되돌린다. */
    fun unbind(context: Context) {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        try {
            cm.bindProcessToNetwork(null)
        } catch (_: Exception) {
        }
        boundNetwork = null
        boundToGlasses = false
    }

    /** 지금 인터넷이 되는 기본 네트워크가 있는지. */
    fun hasInternet(context: Context): Boolean = try {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm?.activeNetwork)
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    } catch (_: Exception) {
        false
    }
}
