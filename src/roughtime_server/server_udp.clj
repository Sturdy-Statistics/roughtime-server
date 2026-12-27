(ns roughtime-server.server-udp
  (:require
   [clojure.core.async :as a]
   [roughtime-server.config :as config]
   [roughtime-server.supervision :as supervision]
   [taoensso.telemere :as t])
  (:import
   (java.net InetSocketAddress PortUnreachableException StandardSocketOptions)
   (java.nio ByteBuffer)
   (java.nio.channels DatagramChannel)))

(set! *warn-on-reflection* true)

(defn- read-request-packet
  "Read a UDP request and return as a byte[].  Drop requests larger than 2048 bytes."
  ^bytes [^ByteBuffer buf {:keys [min-size max-size]}]
  (.flip buf) ;; switch buf from write to read mode
  (let [n (.remaining buf)]
    ;; don't bother processing small or large requests
    (when (<= min-size n max-size)
      (let [ba (byte-array n)]
        (.get buf ba 0 n)
        ba))))

(defn- queue-next-request
  "Read next request.  If successful, put on the `request-channel`.  Puts a map with keys
     `:src` - InetSocketAddress
     `:request-bytes` - bytes
     `:received-ns` - long"
  [^DatagramChannel ch ^ByteBuffer buf request-channel opts]
  ;; prepare buf for writing
  (.clear buf)

  ;; blocking receive; returns the sender address
  (when-let [^InetSocketAddress src (.receive ch buf)] ; fill buffer
    (let [received-ns (System/nanoTime)]
     (when-let [request-packet (read-request-packet buf opts)]
       (let [msg {:src src
                  :request-bytes request-packet
                  :received-ns received-ns
                  :queued-ns (System/nanoTime)}]
         ;; place request on the queue
         (a/>!! request-channel msg))))))

(defn- run-server-loop!
  "Run a blocking UDP server loop on the given channel+buffer until the
  channel is closed."
  [^DatagramChannel ch ^ByteBuffer buf async-req-channel]
  (loop []
    (try
      ;; this runs a blocking receive; execution waits until a
      ;; packet arrives
      (queue-next-request ch buf async-req-channel {:min-size (config/min-msg-size)
                                                    :max-size (config/max-msg-size)})

      ;; A peer error can refer to an earlier send on the shared socket.
      ;; Other receive failures must not spin forever on a broken socket.
      (catch PortUnreachableException ex
        (t/log! {:level :warn
                 :id ::unreachable
                 :limit [[1 1000]]
                 :error ex})))
    (when (.isOpen ch) (recur))))

(defn- run-receiver! [^DatagramChannel ch request-channel termination]
  (try
    (supervision/run-stage! termination :receiver
                            #(run-server-loop! ch (ByteBuffer/allocateDirect 4096) request-channel))
    (finally
      (try (.close ch) (catch Exception _))
      (a/close! request-channel))))

(defn- make-request-channel []
  ;; When the pipeline backs up, replace the oldest unprocessed datagram.
  (a/chan (a/sliding-buffer (config/request-queue-depth))))

(defn run-server!
  "Start a UDP RoughTime server on a background thread.
   Returns the bound channel, receiver thread, stop/join functions, request
   channel and a shared pipeline termination promise.
   Options:
     bind-addr (default \"127.0.0.1\"), port (required)."
  ([port] (run-server! "127.0.0.1" port))
  ([bind-addr port] (run-server! bind-addr port (promise)))
  ([bind-addr port termination]
   (let [request-channel     (make-request-channel)
         ^DatagramChannel ch (DatagramChannel/open)
         buf-size-mb         (config/udp-buffer-size-mb)]

     ;; allow quick restarts
     (.setOption ch StandardSocketOptions/SO_REUSEADDR Boolean/TRUE)
     ;; Request the configured size for each kernel socket buffer.
     (.setOption ch StandardSocketOptions/SO_RCVBUF ^Integer (int (* buf-size-mb 1024 1024)))
     (.setOption ch StandardSocketOptions/SO_SNDBUF ^Integer (int (* buf-size-mb 1024 1024)))

     (.bind ch (InetSocketAddress. ^String bind-addr (int port)))
     (.configureBlocking ch true)

     (let [srv-loop #(run-receiver! ch request-channel termination)
           th (doto (Thread. ^Runnable srv-loop)
                (.setName (format "roughtime-udp-%s:%d" bind-addr (int port))))

           stop-fn (fn [] (try (.close ch) (catch Exception _)))]
       (.start th)
       {:channel ch
        :termination termination
        :request-channel request-channel
        :thread th
        :stop stop-fn
        :join (fn [& {:keys [msec] :or {msec 0}}] (.join th (long msec)))
        :alive? (fn [] (.isAlive th))}))))
