(ns roughtime-client.cli
  (:require
   [clojure.string :as string]
   [roughtime-protocol.client-udp]
   [roughtime-protocol.config :refer [ecosystem]]
   [babashka.cli :as cli])
  (:import
   (java.net URI URISyntaxException)
   (java.util Base64)))

(set! *warn-on-reflection* true)

(defn- b64? [s]
  (try
    (when (string? s)
      (-> (Base64/getDecoder) (.decode ^String s))
      true)
    (catch Exception _ false)))

;; Remove this compatibility check when the pinned protocol exports parse-address.
;; Protocol 0.2.1 splits on every colon, so IPv6 cannot be sent safely.
(defn- check-legacy-address [address]
  (let [^URI uri (try (URI. (str "udp://" address))
                      (catch URISyntaxException _ nil))]
    (when-not (and uri (.getHost uri) (= address (.getRawAuthority uri))
                   (nil? (.getRawUserInfo uri)) (<= 1 (.getPort uri) 65535))
      (throw (ex-info "Invalid UDP address. Expected host:port with port 1–65535."
                      {:address address})))
    (when (string/starts-with? address "[")
      (throw (ex-info "IPv6 requires a newer protocol than 0.2.1. Use :local-deps with the sibling checkout."
                      {:address address})))))

(def ^:private check-address
  (or (ns-resolve 'roughtime-protocol.client-udp 'parse-address)
      check-legacy-address))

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
    {:desc "server address as host:port or [IPv6]:port"
     :coerce :string
     :alias :a}

    :protocol
    {:desc "transport protocol (UDP only)"
     :coerce :string
     :alias :p}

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
        udp (first (filter #(= "udp" (:protocol %)) (:addresses preset)))
        address (get opts :address (:address udp))
        protocol (get opts :protocol "udp")
        server (merge {:msg-size 1024} preset
                      (select-keys opts [:version-no :public-key :msg-size]))]
    (when-not (.equalsIgnoreCase "udp" protocol)
      (throw (ex-info (str "Unsupported transport '" protocol "'. This client supports UDP only.")
                      {:protocol protocol})))
    (when-not address
      (throw (ex-info "No UDP address configured for server" {:server-name (:server-name opts)})))
    (check-address address)
    (assoc server :addresses [{:protocol "udp" :address address}])))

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
