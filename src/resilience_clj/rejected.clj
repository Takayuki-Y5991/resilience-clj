(ns resilience-clj.rejected)

(defn reject
  "Create a rejection response."
  [reason]
  {:resilience/rejected reason})

(defn rejected?
  "Return true if v is a rejection response."
  [v]
  (and (map? v) (contains? v :resilience/rejected)))

(defn reason
  "Extract the rejection reason from v. Returns nil if v is not a rejection."
  [v]
  (when (rejected? v)
    (:resilience/rejected v)))
