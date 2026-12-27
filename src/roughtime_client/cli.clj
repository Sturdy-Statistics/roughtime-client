(ns roughtime-client.cli
  (:require
   [clojure.string :as string]
   [roughtime-protocol.config :refer [ecosystem]]
   [babashka.cli :as cli])
  (:import
   (java.util Base64)))

(set! *warn-on-reflection* true)

(defn- b64? [s]
  (try
    (when (string? s)
      (-> (Base64/getDecoder) (.decode ^String s))
      true)
    (catch Exception _ false)))

(defn- host:port? [s]
  (boolean (and (string? s)
                (re-matches #"^\[?[A-Za-z0-9\-\._:]+\]?:\d{1,5}$" s))))

(defn- protocol? [s]
  (or (nil? s) (#{"udp" "tcp"} (string/lower-case s))))

(defn- pos-long? [x]
  (and (integer? x) (pos? x)))

(defn- in-ecosystem? [name]
  (contains? ecosystem name))

(defn parse-version
  "Parse a version string.
   Accepts decimal (\"0\", \"12\") or hex (\"0x8000000c\").
   Returns a long."
  [s]
  (when-not (string? s)
    (throw (ex-info "Version must be a string" {:value s})))

  (let [s (string/trim s)]
    (cond
      (re-matches #"0[xX][0-9a-fA-F]+" s)
      (Long/parseUnsignedLong (subs s 2) 16)

      (re-matches #"\d+" s)
      (Long/parseLong s)

      :else
      (throw
       (ex-info
        "Invalid version format (expected decimal or hex)"
        {:value s})))))

(def spec
  {:spec
   {:msg-size
    {:coerce :long
     :desc "pad messages to this size in bytes"
     :alias :n
     :validate #(or (nil? %) (pos-long? %))}

    :print-request
    {:coerce :boolean
     :desc "pretty-print the request message"}

    :print-response
    {:coerce :boolean
     :desc "pretty-print the response message"}

    :server-name
    {:desc (format "named server in ecosystem [one of %s]"
                   (string/join
                    ", "
                    (map #(format "\"%s\"" %) (keys ecosystem))))
     :alias :s
     :validate in-ecosystem?}

    :version-no
    {:desc "roughtime version number (e.g. \"0x8000000c\")"
     :coerce parse-version
     :alias :V}

    :public-key
    {:desc "public key for server in base-64"
     :alias :k
     :validate b64?}

    :address
    {:desc "server address, including port number (e.g. \"roughtime.int08h.com:2002\")"
     :alias :a
     :validate host:port?}

    :protocol
    {:desc "server protocol [tcp or udp]"
     :alias :p
     :validate protocol?}

    :chain
    {:coerce :boolean
     :desc "query five servers twice in one shuffled order as a single chain"}}})

(defn usage
  [spec]
  (cli/format-opts (merge spec {:order (vec (keys (:spec spec)))})))

(defn- have-triple? [opts]
  (every? #(some? (get opts %)) [:version-no :public-key :address]))

(defn- server-map [opts]
  ;; Keep supplied values distinct from defaults until the preset is known.
  (let [preset (get ecosystem (:server-name opts))
        endpoint (merge {:protocol "udp"} (first (:addresses preset))
                        (select-keys opts [:protocol :address]))
        server (merge {:msg-size 1024} preset
                      (select-keys opts [:version-no :public-key :msg-size]))]
    (assoc server :addresses [(update endpoint :protocol string/lower-case)])))

(defn parse
  "Return a CLI mode or a complete server and its display options."
  [argv]
  (let [{:keys [opts]} (cli/parse-args argv spec)]
    (cond
      (or (:help opts) (:h opts)) {:help true}
      (:chain opts) {:chain true}
      (or (:server-name opts) (have-triple? opts))
      (assoc (select-keys opts [:print-request :print-response]) :server (server-map opts))
      :else
      (throw (ex-info "Provide --server-name or all of --version-no, --public-key and --address."
                      {})))))
