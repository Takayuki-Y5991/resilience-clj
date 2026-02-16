(ns resilience-clj.rejected-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; 8.1 rejected?
;; ---------------------------------------------------------------------------

(deftest rejected?-test
  (testing "detects rejection responses"
    (is (true? (rejected/rejected? {:resilience/rejected :circuit-open})))
    (is (true? (rejected/rejected? {:resilience/rejected :timeout}))))
  (testing "returns false for non-rejection values"
    (is (false? (rejected/rejected? {:status 200})))
    (is (false? (rejected/rejected? nil)))
    (is (false? (rejected/rejected? "hello")))
    (is (false? (rejected/rejected? 42)))))

;; ---------------------------------------------------------------------------
;; 8.2 reason
;; ---------------------------------------------------------------------------

(deftest reason-test
  (testing "extracts the rejection reason"
    (is (= :circuit-open (rejected/reason {:resilience/rejected :circuit-open})))
    (is (= :timeout (rejected/reason {:resilience/rejected :timeout}))))
  (testing "returns nil for non-rejection values"
    (is (nil? (rejected/reason {:status 200})))
    (is (nil? (rejected/reason nil)))))

;; ---------------------------------------------------------------------------
;; 8.3 reject
;; ---------------------------------------------------------------------------

(deftest reject-test
  (testing "creates a rejection response"
    (is (= {:resilience/rejected :circuit-open} (rejected/reject :circuit-open)))
    (is (= {:resilience/rejected :timeout} (rejected/reject :timeout)))
    (is (= {:resilience/rejected :bulkhead-full} (rejected/reject :bulkhead-full)))))
