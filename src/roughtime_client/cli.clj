(ns roughtime-client.cli
  (:require
   [clojure.string :as string]
   [roughtime-protocol.client-udp]
   [roughtime-protocol.config :as config :refer [ecosystem]]
   [babashka.cli :as cli])
  (:import
   (java.net URI URISyntaxException)
   (java.util Base64)))

(set! *warn-on-reflection* true)

(defn- public-key? [s]
  (and (string? s)
       (try (= 32 (alength (.decode (Base64/getDecoder) ^String s)))
            (catch IllegalArgumentException _ false))))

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

(defn parse-version
  "Parse a decimal or hexadecimal wire version."
  [s]
  (when-not (string? s)
    (throw (ex-info "Version must be a string" {:value s})))

  (let [s (string/trim s)]
    (cond
      (re-matches #"0[xX][0-9a-fA-F]+" s)
      (Long/parseLong (subs s 2) 16)

      (re-matches #"\d+" s)
      (Long/parseLong s)

      :else
      (throw
       (ex-info
        "Invalid version format (expected decimal or hex)"
        {:value s})))))

(defn- option-error! [{:keys [option cause msg]}]
  (throw (ex-info (case cause
                    :coerce (str "Missing or invalid value for --" (name option))
                    :restrict (str "Unknown option --" (name option))
                    msg)
                  {:option option})))

(def spec
  {:restrict true
   :error-fn option-error!
   :spec
   {:msg-size
    {:coerce :long
     :desc "message bytes in multiples of 4 (Google 1024–2048, IETF 1012–2048)"
     :alias :n}

    :print-request
    {:coerce :boolean
     :desc "pretty-print the request message"}

    :print-response
    {:coerce :boolean
     :desc "pretty-print the response message"}

    :server-name
    {:desc (str "server preset, one of " (string/join ", " (sort (keys ecosystem))))
     :coerce :string
     :alias :s
     :validate #(contains? ecosystem %)}

    :version-no
    {:desc "wire version in decimal or hex (Google 0, draft 12 0x8000000c)"
     :coerce parse-version
     :alias :V}

    :public-key
    {:desc "server Ed25519 public key (32 bytes encoded in Base64)"
     :coerce :string
     :alias :k}

    :address
    {:desc "host:port or [IPv6]:port (IPv6 requires a protocol newer than 0.2.1)"
     :coerce :string
     :alias :a}

    :protocol
    {:desc "transport protocol (UDP only)"
     :coerce :string
     :alias :p}

    :help
    {:coerce :boolean
     :alias :h
     :desc "show this help and exit"}

    :chain
    {:coerce :boolean
     :desc "use alone to query five servers twice in one shuffled order"}}})

(defn usage []
  (str "clj -M:run --server-name NAME [overrides]\n"
       "clj -M:run --address HOST:PORT --public-key KEY --version-no VERSION\n"
       "clj -M:run --chain\n\n"
       (cli/format-opts (assoc spec :order [:server-name :address :protocol :public-key
                                            :version-no :msg-size :print-request
                                            :print-response :chain :help]))))

(defn- have-triple? [opts]
  (every? #(some? (get opts %)) [:version-no :public-key :address]))

(defn- check-request [{:keys [version-no public-key msg-size]}]
  (when-not (contains? config/supported-versions-set version-no)
    (throw (ex-info (str "Unsupported --version-no " version-no ". Use a supported wire version.")
                    {:version-no version-no})))
  (when-not (public-key? public-key)
    (throw (ex-info "--public-key must decode from Base64 to exactly 32 bytes." {})))
  ;; Google has no packet header. Use the default server ceiling for CLI requests.
  (let [minimum (if (zero? version-no) 1024 config/min-msg-size)]
    (when-not (and (integer? msg-size) (<= minimum msg-size 2048) (zero? (mod msg-size 4)))
      (throw (ex-info (str "--msg-size must be a multiple of 4 from " minimum " to 2048 bytes.")
                      {:msg-size msg-size})))))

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
    (check-request server)
    (assoc server :addresses [{:protocol "udp" :address address}])))

(defn parse
  "Return a CLI mode or a complete server and its display options."
  [argv]
  (let [{:keys [opts args]} (cli/parse-args argv spec)]
    (when (seq args)
      (throw (ex-info (str "Unexpected argument " (first args)) {:args args})))
    (cond
      (:help opts) {:help true}
      (and (:chain opts) (seq (dissoc opts :chain)))
      (throw (ex-info "Use --chain alone. It queries the five default servers." {}))
      (:chain opts) {:chain true}
      (or (:server-name opts) (have-triple? opts))
      (assoc (select-keys opts [:print-request :print-response]) :server (server-map opts))
      :else
      (throw (ex-info "Provide --server-name or all of --version-no, --public-key and --address."
                      {})))))
