(ns samizdat.fake-reload
  "A stand-in for jolt.reload with the same init/reload contract, so the
  source samizdat.repl.reload generates can be evaluated in the test process
  on a jolt that does not ship jolt.reload.")

(def calls (atom []))

(def next-result (atom {:unloaded [] :loaded []}))

(defn init [opts]
  (swap! calls conj [:init opts])
  nil)

(defn reload [opts]
  (swap! calls conj [:reload opts])
  @next-result)
