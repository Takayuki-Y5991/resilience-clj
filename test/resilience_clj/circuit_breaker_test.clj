(ns resilience-clj.circuit-breaker-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.circuit-breaker :as cb]))

;; ---------------------------------------------------------------------------
;; Helpers
;; ---------------------------------------------------------------------------

(defn- succeeding-fn
  "Always succeeds."
  [& _args]
  {:status 200 :body "ok"})

(defn- failing-fn
  "Always throws an exception."
  [& _args]
  (throw (ex-info "connection refused" {:type :connection-error})))

(defn- value-failing-fn
  "Returns a failure value instead of throwing."
  [& _args]
  {:status 500 :body "internal server error"})

;; ---------------------------------------------------------------------------
;; 3.1 create
;; ---------------------------------------------------------------------------

(deftest create-test
  (testing "creates a breaker with default config"
    (let [breaker (cb/create {})]
      (is (map? breaker))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker)))

  (testing "creates a breaker with custom config"
    (let [breaker (cb/create {:failure-threshold 3
                              :reset-timeout-ms  5000
                              :half-open-calls   2})]
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.2 status
;; ---------------------------------------------------------------------------

(deftest status-test
  (testing "initial state is :closed"
    (let [breaker (cb/create {})]
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.3 wrap
;; ---------------------------------------------------------------------------

(deftest wrap-success-test
  (testing "returns the original function's result on success"
    (let [breaker   (cb/create {})
          safe-call (cb/wrap breaker succeeding-fn)]
      (is (= {:status 200 :body "ok"} (safe-call)))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest wrap-exception-failure-test
  (testing "exceptions are always counted as failures"
    (let [breaker   (cb/create {:failure-threshold 2})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :closed (cb/status breaker)))
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest wrap-value-failure-test
  (testing "failure? enables return-value-based failure detection"
    (let [breaker   (cb/create {:failure-threshold 2
                                :failure?          (fn [result]
                                                     (and (map? result)
                                                          (>= (:status result) 500)))})
          safe-call (cb/wrap breaker value-failing-fn)]
      (safe-call)
      (is (= :closed (cb/status breaker)))
      (safe-call)
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest success-resets-failure-count-test
  (testing "a success in :closed resets the consecutive-failure count"
    (let [breaker   (cb/create {:failure-threshold 3})
          fail-call (cb/wrap breaker failing-fn)
          ok-call   (cb/wrap breaker succeeding-fn)]
      (dotimes [_ 2] (is (thrown? Exception (fail-call))))
      (ok-call)
      (dotimes [_ 2] (is (thrown? Exception (fail-call))))
      (is (= :closed (cb/status breaker)))
      (is (thrown? Exception (fail-call)))
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.4 circuit open rejection
;; ---------------------------------------------------------------------------

(deftest circuit-open-rejection-test
  (testing "rejects calls with plain data when open"
    (let [breaker   (cb/create {:failure-threshold 1})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (is (= {:resilience/rejected :circuit-open}
             (safe-call)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.5 reset!
;; ---------------------------------------------------------------------------

(deftest reset!-test
  (testing "manual reset returns to :closed"
    (let [breaker   (cb/create {:failure-threshold 1})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (cb/reset! breaker)
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.6 half-open transition (timer-based)
;; ---------------------------------------------------------------------------

(deftest half-open-transition-test
  (testing "transitions to half-open after reset-timeout"
    (let [breaker   (cb/create {:failure-threshold 1
                                :reset-timeout-ms  100})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (Thread/sleep 250)
      (is (= :half-open (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest stale-reset-timer-test
  (testing "a timer armed by an earlier open does not shorten the wait of a later open"
    (let [breaker   (cb/create {:failure-threshold 1
                                :reset-timeout-ms  300})
          safe-call (cb/wrap breaker failing-fn)]
      ;; first open arms the timer (fires at ~t=300, must be ignored)
      (is (thrown? Exception (safe-call)))
      (Thread/sleep 50)
      (cb/reset! breaker)
      ;; second open at ~t=50; its own timer fires around t=350
      (is (thrown? Exception (safe-call)))
      (Thread/sleep 270)
      ;; The stale timer has fired but the second deadline has not
      (is (= :open (cb/status breaker)))
      (Thread/sleep 100)
      ;; The second deadline has elapsed
      (is (= :half-open (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.7 half-open -> closed (on success)
;; ---------------------------------------------------------------------------

(deftest half-open-to-closed-test
  (testing "transitions to closed on success in half-open"
    (let [breaker       (cb/create {:failure-threshold 1
                                    :reset-timeout-ms  100
                                    :half-open-calls   1})
          call-count    (atom 0)
          flaky-fn      (fn [& _]
                          (if (< (swap! call-count inc) 2)
                            (throw (ex-info "fail" {}))
                            {:status 200}))
          safe-call     (cb/wrap breaker flaky-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (Thread/sleep 250)
      (is (= :half-open (cb/status breaker)))
      (is (= {:status 200} (safe-call)))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.8 half-open -> open (on failure)
;; ---------------------------------------------------------------------------

(deftest half-open-to-open-test
  (testing "transitions back to open on failure in half-open"
    (let [breaker   (cb/create {:failure-threshold 1
                                :reset-timeout-ms  100
                                :half-open-calls   1})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (Thread/sleep 250)
      (is (= :half-open (cb/status breaker)))
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.9 shutdown!
;; ---------------------------------------------------------------------------

(deftest shutdown!-test
  (testing "status is still accessible after shutdown"
    (let [breaker (cb/create {})]
      (cb/shutdown! breaker)
      (is (= :closed (cb/status breaker)))))

  (testing "shutdown! is idempotent"
    (let [breaker (cb/create {})]
      (cb/shutdown! breaker)
      (cb/shutdown! breaker)
      (is (= :closed (cb/status breaker))))))

;; ---------------------------------------------------------------------------
;; 3.10 on-state-change callback
;; ---------------------------------------------------------------------------

(deftest on-state-change-test
  (testing "callback is invoked on state transitions"
    (let [changes   (atom [])
          breaker   (cb/create {:failure-threshold 1
                                :on-state-change   (fn [old-status new-status]
                                                     (swap! changes conj [old-status new-status]))})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= [[:closed :open]] @changes))
      (cb/reset! breaker)
      (is (= [[:closed :open] [:open :closed]] @changes))
      (cb/shutdown! breaker))))

(deftest callback-failure-does-not-interfere-test
  (let [breaker (cb/create {:failure-threshold 1 :reset-timeout-ms 30
                            :on-state-change (fn [& _] (throw (ex-info "callback" {})))})
        call (cb/wrap breaker failing-fn)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"connection refused" (call)))
    (Thread/sleep 100)
    (is (= :half-open (cb/status breaker)))
    (is (= :ok ((cb/wrap breaker (constantly :ok)))))
    (is (= :closed (cb/status breaker)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"connection refused" (call)))
    (Thread/sleep 100)
    (is (= :half-open (cb/status breaker)))
    (cb/shutdown! breaker)))

(deftest stale-call-completion-test
  (doseq [result [:success :failure]]
    (let [started (promise) release (promise)
          breaker (cb/create {:failure-threshold 1})
          call (cb/wrap breaker #(do (deliver started true) @release
                                     (if (= result :failure) (throw (ex-info "old" {})) :ok)))
          pending (future (try (call) (catch Exception _ nil)))]
      @started
      (cb/reset! breaker)
      (deliver release true)
      @pending
      (is (= :closed (cb/status breaker)))
      (is (zero? (:failures @(:state breaker))))
      (cb/shutdown! breaker))))

(deftest stale-closed-success-does-not-close-half-open-test
  (let [started (promise) release (promise) half-open (promise)
        breaker (cb/create {:failure-threshold 1 :reset-timeout-ms 30
                            :on-state-change (fn [_ new] (when (= :half-open new) (deliver half-open true)))})
        pending (future ((cb/wrap breaker #(do (deliver started true) @release :ok))))]
    @started
    (is (thrown? Exception ((cb/wrap breaker failing-fn))))
    (is (= true (deref half-open 2000 false)))
    (deliver release true)
    (is (= :ok (deref pending 2000 :timed-out)))
    (is (= :half-open (cb/status breaker)))
    (cb/shutdown! breaker)))

(deftest multiple-half-open-successes-test
  (let [half-open (promise)
        breaker (cb/create {:failure-threshold 1 :reset-timeout-ms 30 :half-open-calls 2
                            :on-state-change (fn [_ new] (when (= :half-open new) (deliver half-open true)))})
        success (cb/wrap breaker (constantly :ok))]
    (is (thrown? Exception ((cb/wrap breaker failing-fn))))
    (is (= true (deref half-open 2000 false)))
    (is (= :ok (success)))
    (is (= :half-open (cb/status breaker)))
    (is (= :ok (success)))
    (is (= :closed (cb/status breaker)))
    (cb/shutdown! breaker)))
