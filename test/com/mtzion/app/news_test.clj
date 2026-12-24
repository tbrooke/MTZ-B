(ns com.mtzion.app.news-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [com.biffweb.sqlite :as biff.sqlite]
            [com.mtzion.app.news :as news]
            [com.mtzion.test-util :refer [with-temp-ctx]]))

(def ^:private newsletter-content #'news/newsletter-content)
(def ^:private reflections-content #'news/reflections-content)

(defn- insert! [ctx table row]
  (biff.sqlite/execute ctx {:insert-into table :values [row]}))

(defn- file [id label category file-date uploaded-at]
  {:id id :filename (str id ".pdf") :label label :category category
   :url (str "https://example.org/" id ".pdf")
   :file_date file-date :uploaded_at uploaded-at})

(defn- post [id title category status]
  {:id id :slug id :title title :category category :status status :published_at 1 :created_at 1})

(deftest the-newest-issue-is-shown-and-older-ones-listed
  (with-temp-ctx [ctx]
    (insert! ctx :file (file "old" "Old Issue" "newsletter" 100 900))
    (insert! ctx :file (file "new" "New Issue" "newsletter" 200 500))
    (insert! ctx :file (file "bul" "A Bulletin" "bulletin" 300 950))
    (let [page (pr-str (newsletter-content ctx))]
      (is (str/includes? page ":src \"https://example.org/new.pdf\""))
      (is (str/includes? page "Old Issue"))
      (is (< (str/index-of page "New Issue") (str/index-of page "Old Issue")))
      (is (not (str/includes? page "A Bulletin"))))))

(deftest reflections-lists-only-published-reflections
  (with-temp-ctx [ctx]
    (insert! ctx :post (post "a" "Shown Reflection" "reflection" "published"))
    (insert! ctx :post (post "b" "Draft Reflection" "reflection" "draft"))
    (insert! ctx :post (post "c" "Plain News" "news" "published"))
    (let [page (pr-str (reflections-content ctx))]
      (is (str/includes? page "Shown Reflection"))
      (is (not (str/includes? page "Draft Reflection")))
      (is (not (str/includes? page "Plain News"))))))
