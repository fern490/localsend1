package expo.modules.localsendnative

import android.content.Context
import android.net.wifi.WifiManager
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Módulo nativo propio (Expo Modules API, compatible con la New Architecture).
 *
 * Expone a JavaScript lo que React Native no trae de fábrica:
 *  1. Un socket UDP con broadcast (descubrimiento de dispositivos).
 *  2. Un Foreground Service (Android no mata la app durante la transferencia).
 *
 * Por esto la app necesita un "development build": Expo Go no incluye este código.
 */
class LocalsendNativeModule : Module() {
  private var socket: DatagramSocket? = null
  private var multicastLock: WifiManager.MulticastLock? = null
  // Los envíos de red no pueden hacerse en el hilo principal de Android.
  private val sendExecutor = Executors.newSingleThreadExecutor()

  private val context: Context
    get() = appContext.reactContext?.applicationContext
      ?: throw IllegalStateException("Contexto de Android no disponible")

  override fun definition() = ModuleDefinition {
    Name("LocalsendNative")

    Events("onUdpMessage", "onUdpError")

    /** Abre el socket UDP en `port` escuchando en todas las interfaces. */
    AsyncFunction("udpStart") { port: Int ->
      stopUdp()
      acquireMulticastLock()
      val s = DatagramSocket(null)
      s.reuseAddress = true
      s.broadcast = true // permite enviar a 255.255.255.255
      s.bind(InetSocketAddress(port))
      socket = s
      Thread({ receiveLoop(s) }, "localsend-udp-rx").apply {
        isDaemon = true
        start()
      }
      true
    }

    /** Envía un datagrama de texto (JSON) a host:port. */
    Function("udpSend") { message: String, host: String, port: Int ->
      val s = socket
      if (s != null && !s.isClosed) {
        sendExecutor.execute {
          try {
            val data = message.toByteArray(Charsets.UTF_8)
            s.send(DatagramPacket(data, data.size, InetAddress.getByName(host), port))
          } catch (e: Exception) {
            sendEvent("onUdpError", mapOf("message" to (e.message ?: "Error al enviar UDP")))
          }
        }
        true
      } else {
        false
      }
    }

    Function("udpStop") {
      stopUdp()
    }

    /**
     * Direcciones de broadcast de cada interfaz activa (ej. 192.168.1.255).
     * Algunos routers/teléfonos filtran 255.255.255.255 pero dejan pasar el
     * broadcast dirigido a la subred, así que mandamos a los dos.
     */
    Function("getBroadcastAddresses") {
      val out = mutableListOf<String>()
      try {
        for (ni in NetworkInterface.getNetworkInterfaces()) {
          if (!ni.isUp || ni.isLoopback) continue
          for (ia in ni.interfaceAddresses) {
            val b = ia.broadcast
            if (ia.address is Inet4Address && b != null) out.add(b.hostAddress ?: continue)
          }
        }
      } catch (_: Exception) {
      }
      out.distinct()
    }

    /** IP local IPv4 (para mostrarla en la UI). */
    Function("getLocalIp") {
      var ip: String? = null
      try {
        loop@ for (ni in NetworkInterface.getNetworkInterfaces()) {
          if (!ni.isUp || ni.isLoopback) continue
          for (addr in ni.inetAddresses) {
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
              ip = addr.hostAddress
              break@loop
            }
          }
        }
      } catch (_: Exception) {
      }
      ip
    }

    Function("startTransferService") { title: String, text: String ->
      TransferService.start(context, title, text)
    }

    Function("updateTransferService") { title: String, text: String, progress: Int ->
      TransferService.update(context, title, text, progress)
    }

    Function("stopTransferService") {
      TransferService.stop(context)
    }

    OnDestroy {
      stopUdp()
    }
  }

  /** Hilo que bloquea en receive() y reenvía cada paquete a JS como evento. */
  private fun receiveLoop(s: DatagramSocket) {
    val buffer = ByteArray(8192)
    while (!s.isClosed) {
      try {
        val packet = DatagramPacket(buffer, buffer.size)
        s.receive(packet)
        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
        sendEvent(
          "onUdpMessage",
          mapOf(
            "data" to text,
            "address" to (packet.address?.hostAddress ?: ""),
            "port" to packet.port
          )
        )
      } catch (e: Exception) {
        if (!s.isClosed) sendEvent("onUdpError", mapOf("message" to (e.message ?: "Error UDP")))
      }
    }
  }

  /**
   * Muchos Android descartan broadcast/multicast entrante para ahorrar
   * batería. El MulticastLock le pide al Wi-Fi que los deje pasar.
   */
  private fun acquireMulticastLock() {
    if (multicastLock?.isHeld == true) return
    val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
    multicastLock = wifi.createMulticastLock("localsend-discovery").apply {
      setReferenceCounted(false)
      acquire()
    }
  }

  private fun stopUdp() {
    try {
      socket?.close()
    } catch (_: Exception) {
    }
    socket = null
    try {
      if (multicastLock?.isHeld == true) multicastLock?.release()
    } catch (_: Exception) {
    }
    multicastLock = null
  }
}
