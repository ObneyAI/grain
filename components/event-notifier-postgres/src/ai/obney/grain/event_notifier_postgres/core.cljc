(ns ai.obney.grain.event-notifier-postgres.core
  "Postgres LISTEN/NOTIFY bridge for cross-instance event notification.
   Uses a dedicated JDBC connection (not from the pool) to LISTEN on
   the grain_events channel. On Jolt the connection is jolt-lang/db's, and
   notifications are read through libpq (see the libpq namespace)."
  (:require [com.brunobonacci.mulog :as u]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.pubsub.interface :as pubsub]
            #?@(:jolt [[ai.obney.grain.event-notifier-postgres.libpq :as libpq]]
                :clj [[ai.obney.grain.event-store-v3.interface.write-retry :as retry]
                      [hikari-cp.core :as hikari]]))
  #?(:clj (:import [com.zaxxer.hikari.util PropertyElf]
                   [org.postgresql PGConnection]
                   [org.postgresql.ds PGSimpleDataSource])))

(defn- close-quietly [conn]
  (try (when (and conn (not (.isClosed conn))) (.close conn))
       (catch Throwable _ nil)))

(defn- listening
  "conn, after (listen! conn). Closes it if that throws."
  [conn listen!]
  (try (listen! conn)
       conn
       (catch Throwable t
         (close-quietly conn)
         (throw t))))

#?(:jolt
   (defn- connect [config] (libpq/connect config))
   :clj
   (defn- connect
     "A connection of its own to the database config names. hikari-cp turns the
     options into pgjdbc's properties, as it does for the event store's pool, so
     both connect in the same way and refuse the same options. The connection is
     not pooled: pool options are accepted and have no effect."
     ^java.sql.Connection [{:keys [username password] :as config}]
     (let [options (-> (retry/datasource-options config)
                       (dissoc :type :auth)
                       (assoc :adapter "postgresql"))
           ;; Names the connection in pg_stat_activity.
           options (merge {:application-name "grain-event-notifier"} options)
           datasource (PGSimpleDataSource.)]
       (PropertyElf/setTargetFromProperties
        datasource (.getDataSourceProperties (hikari/datasource-config options)))
       (.getConnection datasource username password))))

#?(:jolt
   (defn- open-listen-connection
     "Opens a dedicated connection and issues LISTEN grain_events."
     [config]
     (listening (connect config) #(libpq/listen! % "grain_events")))
   :clj
   (defn- open-listen-connection
     "Opens a raw JDBC connection and issues LISTEN grain_events."
     [config]
     (listening (connect config)
                (fn [^java.sql.Connection conn]
                  ;; Disable auto-commit for LISTEN
                  (.setAutoCommit conn false)
                  (with-open [stmt (.createStatement conn)]
                    (.execute stmt "LISTEN grain_events"))
                  (.commit conn)))))

(defn- notification-poller
  "A function returning the payloads of the notifications conn has received,
  waiting up to 100 ms for one."
  [conn]
  #?(:jolt (fn []
             (let [payloads (libpq/notifications conn)]
               (if (seq payloads)
                 payloads
                 (do (libpq/await-input conn 100)
                     (libpq/notifications conn)))))
     :clj (let [pg-conn (.unwrap conn PGConnection)]
            (fn []
              (map #(.getParameter %) (.getNotifications pg-conn 100))))))

(def ^:private first-reconnect-delay-ms 100)
(def ^:private max-reconnect-delay-ms 5000)

(defn- pause
  "Sleep for ms, waking early once running is false."
  [running ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (while (and @running (< (System/currentTimeMillis) deadline))
      (Thread/sleep (long (min 50 (max 1 (- deadline (System/currentTimeMillis)))))))))

(defn- reconnect!
  "Reopen the listening connection after it failed, waiting a doubling delay,
  capped at max-reconnect-delay-ms, before each attempt. Returns the new
  connection, or nil once the listener is stopped."
  [config running]
  (loop [delay first-reconnect-delay-ms]
    (pause running delay)
    (when @running
      (or (try (open-listen-connection config)
               (catch Throwable t
                 (u/log ::listener-reconnect-failed :exception t :retry-in-ms
                        (min max-reconnect-delay-ms (* 2 delay)))
                 nil))
          (recur (min max-reconnect-delay-ms (* 2 delay)))))))

(defn start-listener
  "Start listening on the grain_events channel.
   config keys:
     :connection-config - Postgres connection map (server-name, port-number, etc.)
     :on-notification   - fn called with the notification payload string
     :on-reconnect      - optional fn called after a lost connection has been
                          reopened; notifications sent while it was down are lost

   If the connection fails, the listener reopens it, waiting longer after each
   failed attempt. Returns a listener map that can be passed to stop-listener;
   its :connection is an atom holding the current connection."
  [{:keys [connection-config on-notification on-reconnect]}]
  (let [connection (atom (open-listen-connection connection-config))
        running (atom true)
        thread (Thread.
                (fn []
                  (u/log ::listener-started)
                  (try
                    (loop [poll! (notification-poller @connection)]
                      (when @running
                        (if-let [failure (try
                                           (doseq [payload (poll!)]
                                             (try
                                               (on-notification payload)
                                               (catch Throwable t
                                                 (u/log ::notification-handler-error :exception t))))
                                           nil
                                           (catch Throwable t t))]
                          (when @running
                            (u/log ::listener-connection-lost :exception failure)
                            (close-quietly @connection)
                            (when-let [conn (reconnect! connection-config running)]
                              (reset! connection conn)
                              ;; Stopped while connecting: the finally closes it.
                              (when @running
                                (u/log ::listener-reconnected)
                                (when on-reconnect
                                  (try (on-reconnect)
                                       (catch Throwable t
                                         (u/log ::reconnect-handler-error :exception t))))
                                (recur (notification-poller conn)))))
                          (recur poll!))))
                    ;; stop-listener waits only so long for this thread, so the
                    ;; connection it opened last is this thread's to close.
                    (finally (close-quietly @connection)))))]
    (.setDaemon thread true)
    (.setName thread "grain-event-notifier")
    (.start thread)
    {:connection connection
     :thread thread
     :running running}))

(defn stop-listener
  "Stop the LISTEN connection and background thread."
  [{:keys [connection thread running]}]
  (when running
    (reset! running false))
  (when thread
    (.join thread 2000))
  (when connection
    (close-quietly @connection))
  (u/log ::listener-stopped))

(defn start-bridge
  "Start a LISTEN/NOTIFY bridge that reads new events from the event store
   and publishes them to the local pubsub when a notification arrives.

   On each notification:
   1. Parse tenant-id from the payload
   2. Read all events for that tenant since the last known event
   3. Publish each event to the local pubsub with :grain/tenant-id attached

   config keys:
     :connection-config - Postgres connection map
     :event-store       - the event store instance
     :event-pubsub      - the local pubsub instance"
  [{:keys [connection-config event-store event-pubsub]}]
  (let [;; Track last-seen event id per tenant for incremental reads
        watermarks (atom {})
        notify-count (atom 0)
        read-count (atom 0)
        publish-count (atom 0)
        empty-read-count (atom 0)
        trace-log (atom [])
        catch-up! (fn [tenant-id-str]
                    (try
                      (let [tenant-id (java.util.UUID/fromString tenant-id-str)
                            last-id (get @watermarks tenant-id)
                            read-args (cond-> {:tenant-id tenant-id}
                                        last-id (assoc :after last-id))
                            events (into []
                                     (remove #(= :grain/tx (:event/type %)))
                                     (es/read event-store read-args))
                            last-event-id (when (seq events) (:event/id (last events)))]
                        (swap! read-count inc)
                        (if (seq events)
                          (do
                            (swap! watermarks assoc tenant-id last-event-id)
                            (swap! publish-count + (count events))
                            ;; Trace: record what we read
                            (swap! trace-log conj
                                   {:tenant (str tenant-id)
                                    :watermark-before (str last-id)
                                    :watermark-after (str last-event-id)
                                    :events-read (count events)
                                    :event-ids (mapv #(str (:event/id %)) events)})
                            (doseq [event events]
                              (pubsub/pub event-pubsub
                                          {:message (assoc event :grain/tenant-id tenant-id)})))
                          (swap! empty-read-count inc)))
                      (catch Throwable t
                        (u/log ::bridge-error :tenant-id tenant-id-str :exception t))))
        listener (start-listener
                  {:connection-config connection-config
                   :on-notification (fn [tenant-id-str]
                                      (swap! notify-count inc)
                                      (catch-up! tenant-id-str))
                   ;; Notifications sent while the connection was down are
                   ;; lost: catch up every tenant this bridge has seen.
                   :on-reconnect (fn []
                                   (doseq [tenant-id (keys @watermarks)]
                                     (catch-up! (str tenant-id))))})]
    {:listener listener
     :watermarks watermarks
     :stats {:notify-count notify-count
             :read-count read-count
             :publish-count publish-count
             :empty-read-count empty-read-count}
     :trace-log trace-log}))

(defn stop-bridge
  "Stop the bridge."
  [{:keys [listener]}]
  (when listener
    (stop-listener listener)))
