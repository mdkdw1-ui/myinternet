package com.myinternet.share

import android.content.Context
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStreamReader
import java.net.*

object Socks5Test {
    /**
     * v1.32: 아무 Wi-Fi 나 고르지 않고, 테스트 대상 host 와 같은 서브넷/게이트웨이의
     * non-VPN Wi-Fi 를 고른다 (인터넷 capability 없는 핫스팟 Wi-Fi 포함).
     */
    private fun getWifiNetwork(ctx: Context, host: String): android.net.Network? =
        NetUtil.findWifiNetwork(ctx, host)

    fun tcp(ctx: Context?, host: String, port: Int, bindWifi: Boolean = true): String {
        var s: Socket? = null
        return try {
            val factory = if (bindWifi) ctx?.let { getWifiNetwork(it, host)?.socketFactory } else null
            val sock: Socket = factory?.createSocket() ?: Socket()
            s = sock
            sock.connect(InetSocketAddress(host, port), 5000)
            sock.soTimeout = 5000
            val o = sock.getOutputStream()
            val i = DataInputStream(sock.getInputStream())
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            val r = ByteArray(2)
            i.readFully(r)
            if (r[0].toInt() != 5 || r[1].toInt() != 0) return "핸드셰이크 실패"
            o.write(byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 0, 80))
            o.flush()
            val rep = ByteArray(10)
            i.readFully(rep)
            if (rep[1].toInt() != 0) return "CONNECT 실패 코드 ${rep[1]}"
            o.write("HEAD / HTTP/1.0\r\nHost: 1.1.1.1\r\n\r\n".toByteArray())
            o.flush()
            val line = BufferedReader(InputStreamReader(i)).readLine()
            "OK ($line)"
        } catch (e: Exception) {
            "실패: ${e.javaClass.simpleName} ${e.message}"
        } finally {
            try { s?.close() } catch (_: Exception) {}
        }
    }

    fun udp(ctx: Context?, host: String, port: Int, bindWifi: Boolean = true): String {
        var s: Socket? = null
        var ds: DatagramSocket? = null
        return try {
            val factory = if (bindWifi) ctx?.let { getWifiNetwork(it, host)?.socketFactory } else null
            val sock: Socket = factory?.createSocket() ?: Socket()
            s = sock
            sock.connect(InetSocketAddress(host, port), 5000)
            sock.soTimeout = 5000
            val o = sock.getOutputStream()
            val i = DataInputStream(sock.getInputStream())
            o.write(byteArrayOf(5, 1, 0))
            o.flush()
            val r = ByteArray(2)
            i.readFully(r)
            o.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            o.flush()
            val rep = ByteArray(10)
            i.readFully(rep)
            if (rep[1].toInt() != 0) return "ASSOCIATE 실패 코드 ${rep[1]}"
            val up = ((rep[8].toInt() and 255) shl 8) or (rep[9].toInt() and 255)
            val dns = byteArrayOf(
                0x12, 0x34, 0x01, 0x00, 0, 1, 0, 0, 0, 0, 0, 0,
                7, 101, 120, 97, 109, 112, 108, 101, 3, 99, 111, 109, 0, 0, 1, 0, 1
            )
            val hdr = byteArrayOf(0, 0, 0, 1, 8, 8, 8, 8, 0, 53)
            val pkt = hdr + dns
            val dg = DatagramSocket()
            ds = dg
            try {
                if (bindWifi && ctx != null) {
                    getWifiNetwork(ctx, host)?.bindSocket(dg)
                }
            } catch (_: Throwable) {}
            dg.soTimeout = 4000
            dg.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(host), up))
            val buf = ByteArray(2048)
            val rp = DatagramPacket(buf, buf.size)
            dg.receive(rp)
            "OK (응답 ${rp.length}바이트)"
        } catch (e: Exception) {
            "실패: ${e.javaClass.simpleName} ${e.message}"
        } finally {
            try { s?.close() } catch (_: Exception) {}
            try { ds?.close() } catch (_: Exception) {}
        }
    }
}
