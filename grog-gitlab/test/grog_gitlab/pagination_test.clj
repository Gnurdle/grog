(ns grog-gitlab.pagination-test
  "Pagination regression, asserted against a fake HTTP layer.

  The bug this guards is not 'the list is short'. It is that `fetch-all` asked for
  `per_page=100` and then decided whether to continue by COUNTING rows, so a full
  first page was read as 'there is a next page' regardless — and a caller that
  read only page 1 got a truncated list that looked complete. 356 issues read as
  the first 100 of them, and the splits computed from it were wrong in a way that
  looked like a real answer.

  Only `x-next-page` is a safe signal. This test feeds a fake response whose
  BODY looks like a complete last page AND whose body is shorter than per_page,
  and asserts every page is still followed."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.data.json :as json]
            [grog-gitlab.main :as g]))

(def ^:private pages
  "Three pages of 2, then a last page of 1 — each SMALLER than per_page, which is
  exactly the shape the old counting rule would have stopped on after page 1."
  {1 [{:iid 1} {:iid 2}]
   2 [{:iid 3} {:iid 4}]
   3 [{:iid 5}]})

(defn- fake-api
  "A stand-in for `api-get` that returns the page asked for and an x-next-page
  header that is present until the last page, then absent."
  [tail]
  (let [page (or (some-> (re-find #"page=(\d+)" tail) second parse-long) 1)
        body (get pages page [])
        nxt  (when (contains? pages (inc page)) (str (inc page)))]
    {:status 200
     ;; REAL JSON, not pr-str: Clojure keywords are not valid JSON
     :body (json/write-str body)
     ;; header names as clj-http normalises them: lowercase keywords
     :headers (cond-> {:content-type "application/json"}
                 nxt (assoc :x-next-page nxt))}))

(deftest fetch-all-follows-x-next-page-not-row-count
  (with-redefs [g/api-get fake-api]
    (let [got (#'g/fetch-all (fn [page] (str "/projects/49/issues?page=" page)))]
      (testing "every page is followed, even when each page is short"
        (is (= [1 2 3 4 5] (mapv :iid got))
            "a page shorter than per_page must NOT be treated as the last page"))
      (testing "and it stops when x-next-page is absent"
        (is (= 5 (count got)))))))

(deftest fetch-all-stops-on-a-missing-header
  (with-redefs [g/api-get (fn [_] {:status 200 :body "[{\"iid\":1}]" :headers {}})]
    (is (= [{:iid 1}] (#'g/fetch-all (fn [_] "/x?page=1")))
        "a missing x-next-page means the last page, whatever the row count")))

(deftest parse-body-reads-keyword-keys
  (testing "a JSON body parses to KEYWORD keys"
    ;; `(:labels issue)` reads nil against string keys, and an all-nil result
    ;; looks like 'no labels' rather than a key mismatch
    (let [m (#'g/parse-body {:body "{\"labels\":[\"development\"],\"state\":\"opened\"}"})]
      (is (= ["development"] (:labels m)))
      (is (= "opened" (:state m))))))
