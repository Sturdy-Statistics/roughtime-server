(ns roughtime-server.server-udp
  (:require
   [clojure.core.async :as a]
   [roughtime-server.config :as config]
   [roughtime-server.stats :as stats]
   [roughtime-server.supervision :as supervision]
   [taoensso.telemere :as t])
  (:import
   (java.net InetSocketAddress PortUnreachableException StandardSocketOptions)
   (java.nio ByteBuffer)
   (java.nio.channels DatagramChannel)))

(set! *warn-on-reflection* true)

(def ^:private ietf-magic
  ;; Read both the constant and the receive buffer in ByteBuffer's default order.
  (.getLong (ByteBuffer/wrap (.getBytes "ROUGHTIM" "US-ASCII"))))

(defn- read-request-packet
  "Check the datagram floor and message bounds before allocating a copy.
  A full buffer may have lost the tail of a larger datagram."
  ^bytes [^ByteBuffer buf {:keys [min-size max-size]}]
  (.flip buf)
  (let [n (.remaining buf)]
    (when (and (<= config/min-packet-size n) (< n (.capacity buf)))
      (let [header (if (= ietf-magic (.getLong buf 0)) config/ietf-header-size 0)]
        (when (<= min-size (- n header) max-size)
          (let [ba (byte-array n)]
            (.get buf ba)
            ba))))))

(defn- queue-next-request
  "Read next request.  If successful, put on the `request-channel`.  Puts a map with keys
     `:src` - InetSocketAddress
     `:request-bytes` - bytes
     `:received-ns` - long"
  [^DatagramChannel ch ^ByteBuffer buf request-channel {:keys [counters] :as opts}]
  ;; prepare buf for writing
  (.clear buf)

  ;; blocking receive; returns the sender address
  (when-let [^InetSocketAddress src (.receive ch buf)] ; fill buffer
    (let [received-ns (System/nanoTime)]
      (stats/increment! counters :received)
      (if-let [packet (read-request-packet buf opts)]
        (when-not (a/>!! request-channel {:src src :request-bytes packet
                                         :received-ns received-ns :queued-ns (System/nanoTime)})
          ;; Intake closed while the socket was still draining replies.
          (stats/increment! counters :rejected))
        (stats/increment! counters :invalid-size)))))

(defn- run-server-loop!
  "Run a blocking UDP server loop on the given channel+buffer until the
  channel is closed."
  [^DatagramChannel ch ^ByteBuffer buf async-req-channel opts]
  (loop []
    (try
      ;; this runs a blocking receive; execution waits until a
      ;; packet arrives
      (queue-next-request ch buf async-req-channel opts)

      ;; A peer error can refer to an earlier send on the shared socket.
      ;; Other receive failures must not spin forever on a broken socket.
      (catch PortUnreachableException ex
        (t/log! {:level :warn
                 :id ::unreachable
                 :limit [[1 1000]]
                 :error ex})))
    (when (.isOpen ch) (recur))))

(defn- run-receiver! [^DatagramChannel ch request-channel termination counters]
  (try
    (supervision/run-stage! termination :receiver
                            #(run-server-loop! ch (ByteBuffer/allocateDirect config/receive-buffer-size)
                                               request-channel
                                               {:counters counters
                                                :min-size (config/min-msg-size)
                                                :max-size (config/max-msg-size)}))
    (finally
      (try (.close ch) (catch Exception _))
      (a/close! request-channel))))

(defn- make-request-channel [counters]
  ;; core.async 1.8.741 runs the transducer under the channel lock immediately
  ;; before insertion. Checking outside the put would race a concurrent take.
  (let [depth (config/request-queue-depth)
        buf (a/sliding-buffer depth)]
    (a/chan buf (map (fn [request]
                       (when (= depth (count buf))
                         (stats/increment! counters :overload-dropped))
                       request)))))

(defn run-server!
  "Start a UDP RoughTime server on a background thread.
   Returns the bound channel, receiver thread, stop/join functions, request
   channel and a shared pipeline termination promise.
   Options:
     bind-addr (default \"127.0.0.1\"), port (required)."
  ([port] (run-server! "127.0.0.1" port))
  ([bind-addr port] (run-server! bind-addr port (promise)))
  ([bind-addr port termination]
   (let [counters            (stats/counters)
         request-channel     (make-request-channel counters)
         ^DatagramChannel ch (DatagramChannel/open)
         buf-size-mb         (config/udp-buffer-size-mb)]

     ;; allow quick restarts
     (.setOption ch StandardSocketOptions/SO_REUSEADDR Boolean/TRUE)
     ;; Request the configured size for each kernel socket buffer.
     (.setOption ch StandardSocketOptions/SO_RCVBUF ^Integer (int (* buf-size-mb 1024 1024)))
     (.setOption ch StandardSocketOptions/SO_SNDBUF ^Integer (int (* buf-size-mb 1024 1024)))

     (.bind ch (InetSocketAddress. ^String bind-addr (int port)))
     (.configureBlocking ch true)

     (let [srv-loop #(run-receiver! ch request-channel termination counters)
           th (doto (Thread. ^Runnable srv-loop)
                (.setName (format "roughtime-udp-%s:%d" bind-addr (int port))))

           stop-fn (fn [] (try (.close ch) (catch Exception _)))]
       (.start th)
       {:channel ch
        :counters counters
        :termination termination
        :request-channel request-channel
        :thread th
        :stop stop-fn
        :join (fn [& {:keys [msec] :or {msec 0}}] (.join th (long msec)))
        :alive? (fn [] (.isAlive th))}))))
