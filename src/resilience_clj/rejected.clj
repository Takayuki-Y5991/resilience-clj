(ns resilience-clj.rejected)

(defn reject
  "拒否レスポンスを生成する。"
  [reason]
  {:resilience/rejected reason})

(defn rejected?
  "値が拒否レスポンスかどうかを判定する。"
  [v]
  (and (map? v) (contains? v :resilience/rejected)))

(defn reason
  "拒否レスポンスから理由を取得する。拒否でなければ nil。"
  [v]
  (when (rejected? v)
    (:resilience/rejected v)))
