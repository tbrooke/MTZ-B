(ns com.mtzion.app.library
  "The Media pane — upload before you know where a picture is going, then find
  it again later.

  Two things the old /admin/images screen could not do. Uploading was only
  reachable from inside something else (the Tiptap image button, or a one-file
  form), so a set of photos from an event had nowhere to land until somebody had
  already decided what to write about them. And there was no local record of an
  image at all — the screen called Cloudflare on every render — so nothing could
  be searched, grouped, or made into a gallery."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [com.mtzion.lib.cloudflare :as cf]
            [com.mtzion.lib.middleware :refer [wrap-signed-in]]
            [com.mtzion.lib.r2 :as r2]
            [com.mtzion.lib.ui :as ui]
            [com.mtzion.model.media :as media]
            [com.mtzion.model.normalize :as normalize]
            [com.mtzion.ui.console :as con]
            [com.biffweb.sqlite :as biff.sqlite]
            [lambdaisland.hiccup :as hiccup]))

(defn- date-str [epoch] (normalize/epoch->date-str epoch))

(defn- qs [{:keys [album category q]}]
  (let [parts (cond-> []
                (= :none album)  (conj "album=none")
                (string? album)  (conj (str "album=" album))
                (seq category)   (conj (str "category=" category))
                (seq q)          (conj (str "q=" q)))]
    (if (seq parts) (str "?" (str/join "&" parts)) "")))

(defn- filters-of [{:keys [query-params]}]
  {:album    (case (get query-params "album")
               nil    nil
               "none" :none
               (get query-params "album"))
   :category (get query-params "category")
   :q        (get query-params "q")})

;; ---------------------------------------------------------------------------
;; PDFs — kept in R2 and the `file` table, not in Cloudflare Images
;; ---------------------------------------------------------------------------

(def document-types
  [["newsletter" "Newsletter"]
   ["bulletin"   "Sunday Bulletin"]
   ["slides"     "Presentation Slides"]
   ["other"      "Other"]])

(def ^:private upload-kinds
  "One selector for both sorts of upload. A PDF's choice is prefixed so it can
  be told apart from an image kind."
  (into (vec media/categories)
        (for [[v label] document-types] [(str "pdf:" v) (str "PDF — " label)])))

(defn- exec [ctx honey]
  (normalize/snake-keys-all (biff.sqlite/execute ctx honey)))

(defn- documents [ctx]
  (exec ctx {:select   :*
             :from     :file
             :order-by [[[:coalesce :file_date :uploaded_at] :desc]]}))

(defn- document [ctx id]
  (first (exec ctx {:select :* :from :file :where [:= :id id]})))

(defn- pdf? [{:keys [filename content-type]}]
  (or (= "application/pdf" content-type)
      (str/ends-with? (str/lower-case (or filename "")) ".pdf")))

(defn- upload-document! [ctx {:keys [filename tempfile size]} {:keys [label category file-date]}]
  (let [id       (str (random-uuid))
        original (str/replace (or filename "file.pdf") #"[^A-Za-z0-9._-]" "_")
        key      (str "files/" id "-" original)]
    ;; R2 first: if it refuses, no row points at a file that isn't there.
    (with-open [in (java.io.FileInputStream. tempfile)]
      (r2/put! ctx key "application/pdf" in size))
    (exec ctx {:insert-into :file
               :values [{:id          id
                         :filename    original
                         :label       (or label original)
                         :category    category
                         :url         (r2/public-url ctx key)
                         :size_bytes  size
                         :file_date   file-date
                         :uploaded_at (normalize/now-epoch)}]})))

(defn- document-rail [ctx selected-id]
  (let [docs  (documents ctx)
        types (into {} document-types)]
    [:aside {:class "con-list"}
     [:div {:class "con-list-head"}
      [:h1 {:class "con-list-title"} "Media"]
      [:a {:href "/console/media/upload" :class "con-btn con-btn--primary"} "+ Upload"]]
     [:div {:class "con-chips"}
      [:a {:href "/console/media" :class "con-chip"} "All"]
      (for [[v label] media/categories]
        [:a {:href (str "/console/media?category=" v) :class "con-chip"} label])
      [:a {:href "/console/media?category=pdf" :class "con-chip is-active"} "PDF"]]
     [:div {:class "con-rows"}
      (for [d docs]
        [:a {:href  (str "/console/media/doc/" (:id d))
             :class (str "con-row" (when (= (:id d) selected-id) " is-selected"))}
         [:span {:class "con-row-main"}
          [:span {:class "con-row-title"} (:label d)]
          [:span {:class "con-row-meta"}
           (str (get types (:category d) "Other")
                (when-let [on (date-str (:file_date d))] (str " · " on)))]]])]]))

(defn- document-detail [ctx d]
  [:section {:class "con-editor"}
   [:form {:method "post" :action (str "/console/media/doc/" (:id d)) :class "con-form"}
    (ui/anti-forgery-field)
    [:div {:class "con-editor-bar"}
     [:span {:class "con-kind"} "PDF"]
     [:div {:class "con-editor-bar-right"}
      [:a {:href (:url d) :target "_blank" :rel "noopener" :class "con-btn con-btn--quiet"} "Open"]
      [:button {:type "submit" :class "con-btn con-btn--primary"} "Save"]
      [:button {:type "submit" :class "con-btn con-btn--danger"
                :formaction (str "/console/media/doc/" (:id d) "/delete")
                :formnovalidate "true"
                :onclick "return confirm('Delete this PDF? It comes off the website and cannot be undone.')"}
       "Delete"]]]
    [:div {:class "con-details-grid con-details-grid--open"}
     (con/field {:label "Label" :hint "The name visitors see"}
                (con/text-input {:name "label" :value (:label d)}))
     (con/field {:label "Type"}
                (con/select-input {:name "category"} document-types (:category d)))
     (con/field {:label "Date" :hint "The issue or Sunday it is for"}
                [:input {:type "date" :name "file_date" :class "con-input"
                         :value (or (date-str (:file_date d)) "")}])]]
   [:iframe {:src (:url d) :title (:label d)
             :style "width:100%; height:70vh; border:1px solid #ccc; margin-top:16px;"}]])

(defn- render-documents [ctx selected]
  (con/page "Media" (con/nav ctx :media)
            [:div {:class "con-pane"}
             (document-rail ctx (:id selected))
             [:div {:class "con-media"}
              (if selected
                (document-detail ctx selected)
                (con/empty-state
                 "Pick a PDF"
                 [:p "Newsletters, bulletins and slides."]
                 [:a {:href "/console/media/upload" :class "con-btn con-btn--primary"} "+ Upload"]))]]))

(defn document-page [{:keys [path-params] :as ctx}]
  (if-let [d (document ctx (:id path-params))]
    (render-documents ctx d)
    {:status 404 :body "No such file"}))

(defn save-document [{:keys [params path-params] :as ctx}]
  (let [id (:id path-params)]
    (when-let [d (document ctx id)]
      (exec ctx {:update :file
                 :set    {:label     (or (not-empty (str/trim (or (:label params) ""))) (:filename d))
                          :category  (or (not-empty (:category params)) "other")
                          :file_date (normalize/local-date->epoch (:file_date params))}
                 :where  [:= :id id]}))
    {:status 303 :headers {"location" (str "/console/media/doc/" id)}}))

(defn delete-document [{:keys [path-params] :as ctx}]
  (when-let [d (document ctx (:id path-params))]
    (when-let [key (r2/key-from-url ctx (:url d))]
      (r2/delete! ctx key))
    (exec ctx {:delete-from :file :where [:= :id (:id d)]}))
  {:status 303 :headers {"location" "/console/media?category=pdf"}})

;; ---------------------------------------------------------------------------
;; Left rail — albums
;; ---------------------------------------------------------------------------

(defn- rail [ctx {:keys [album category q] :as f}]
  (let [albums   (media/albums ctx)
        unfiled  (media/unfiled-count ctx)
        link     (fn [a] (str "/console/media" (qs (assoc f :album a))))]
    [:aside {:class "con-list"}
     [:div {:class "con-list-head"}
      [:h1 {:class "con-list-title"} "Media"]
      [:a {:href "/console/media/upload" :class "con-btn con-btn--primary"} "+ Upload"]]

     [:div {:class "con-chips"}
      [:a {:href (str "/console/media" (qs (assoc f :category nil)))
           :class (str "con-chip" (when-not (seq category) " is-active"))} "All"]
      (for [[v label] media/categories]
        [:a {:href (str "/console/media" (qs (assoc f :category v)))
             :class (str "con-chip" (when (= v category) " is-active"))} label])
      [:a {:href "/console/media?category=pdf" :class "con-chip"} "PDF"]]

     [:form {:method "get" :action "/console/media" :class "con-search"}
      (when (= :none album)  [:input {:type "hidden" :name "album" :value "none"}])
      (when (string? album)  [:input {:type "hidden" :name "album" :value album}])
      (when (seq category)   [:input {:type "hidden" :name "category" :value category}])
      [:input {:type "search" :name "q" :value (or q "")
               :class "con-input con-input--search" :placeholder "Search labels…"}]]

     [:div {:class "con-rows"}
      [:a {:href (str "/console/media" (qs (assoc f :album nil)))
           :class (str "con-row" (when (nil? album) " is-selected"))}
       [:span {:class "con-row-main"}
        [:span {:class "con-row-title"} "Everything"]
        [:span {:class "con-row-meta"} (str (media/total ctx) " images")]]]

      (when (pos? unfiled)
        [:a {:href (link :none) :class (str "con-row" (when (= :none album) " is-selected"))}
         [:span {:class "con-row-main"}
          [:span {:class "con-row-title"} "Not in an album"]
          [:span {:class "con-row-meta"} (str unfiled " images")]]])

      (when (seq albums)
        [:p {:class "con-rail-heading"} "Albums"])
      (for [{a :album n :n} albums]
        [:a {:href (link a) :class (str "con-row" (when (= a album) " is-selected"))}
         [:span {:class "con-row-main"}
          [:span {:class "con-row-title"} a]
          [:span {:class "con-row-meta"} (str n (if (= 1 n) " image" " images"))]]])]]))

;; ---------------------------------------------------------------------------
;; Grid and detail
;; ---------------------------------------------------------------------------

(defn- tile [ctx img selected-id f]
  [:a {:href  (str "/console/media/" (:id img) (qs f))
       :class (str "con-tile" (when (= (:id img) selected-id) " is-selected"))
       :title (or (not-empty (:label img)) (:id img))}
   [:img {:src (media/url ctx (:id img) "public") :alt (or (:alt_text img) "")
          :loading "lazy" :class "con-tile-img"}]
   [:span {:class "con-tile-label"} (or (not-empty (:label img)) "Untitled")]])

(defn- detail [ctx img f]
  [:section {:class "con-editor"}
   [:form {:method "post" :action (str "/console/media/" (:id img)) :class "con-form"}
    (ui/anti-forgery-field)
    [:div {:class "con-editor-bar"}
     [:span {:class "con-kind"} (or (:album img) "Not in an album")]
     [:div {:class "con-editor-bar-right"}
      [:button {:type "submit" :class "con-btn con-btn--primary"} "Save"]
      [:button {:type "submit" :class "con-btn con-btn--danger"
                :formaction (str "/console/media/" (:id img) "/delete")
                :formnovalidate "true"
                :onclick "return confirm('Delete this image from Cloudflare? Anything using it will break. This cannot be undone.')"}
       "Delete"]]]

    [:img {:src (media/url ctx (:id img) "public") :alt (or (:alt_text img) "")
           :class "con-detail-img"}]

    [:div {:class "con-details-grid con-details-grid--open"}
     (con/field {:label "Label" :hint "What this is — how you will find it again"}
                (con/text-input {:name "label" :value (or (:label img) "")}))
     (con/field {:label "Album" :hint "Group a set together — a section can then show the whole album"}
                (con/text-input {:name "album" :value (or (:album img) "")
                                 :list "con-album-list" :placeholder "vbs-2026"}))
     (con/field {:label "Kind"}
                (con/select-input {:name "category"} media/categories (:category img "photo")))
     (con/field {:label "Date taken"}
                [:input {:type "date" :name "taken_on" :class "con-input"
                         :value (or (date-str (:taken_on img)) "")}])
     (con/field {:label "Alt text" :hint "Described for someone who cannot see it" :wide? true}
                (con/text-input {:name "alt_text" :value (or (:alt_text img) "")}))]

    [:datalist {:id "con-album-list"}
     (for [{a :album} (media/albums ctx)] [:option {:value a}])]]

   [:div {:class "con-idbox"}
    [:span {:class "con-label"} "Cloudflare image ID"]
    [:input {:class "con-input con-idbox-input" :readonly "true" :value (:id img)
             :onclick "this.select()"}]
    [:span {:class "con-hint"}
     "Paste this into a section's Image field. Clicking selects it."]]])

;; ---------------------------------------------------------------------------
;; Pages
;; ---------------------------------------------------------------------------

(defn- render [ctx f selected right]
  (let [imgs (media/ls ctx f)]
    (con/page "Media" (con/nav ctx :media)
              [:div {:class "con-pane"}
               (rail ctx f)
               [:div {:class "con-media"}
                (if (empty? imgs)
                  (con/empty-state
                   (if (pos? (media/total ctx)) "Nothing matches that" "No images yet")
                   [:p (if (pos? (media/total ctx))
                         "Try a different album, kind, or search."
                         "Upload a set now and decide where they go later — that is what albums are for.")]
                   [:a {:href "/console/media/upload" :class "con-btn con-btn--primary"} "+ Upload"]
                   [:form {:method "post" :action "/console/media/sync" :style "margin-top:14px;"}
                    (ui/anti-forgery-field)
                    [:button {:type "submit" :class "con-btn con-btn--ghost"}
                     "Index what is already in Cloudflare"]])
                  [:div {:class "con-grid"}
                   (for [i imgs] (tile ctx i selected f))])]
               right])))

(defn- image-pane [{:keys [path-params] :as ctx}]
  (let [f   (filters-of ctx)
        id  (:id path-params)
        img (when id (media/get-one ctx id))]
    (if (and id (nil? img))
      {:status 404 :body "No such image"}
      (render ctx f (:id img)
              (if img
                (detail ctx img f)
                (con/empty-state
                 "Pick an image"
                 [:p "Or upload a batch — one album, one date, as many files as you like."]
                 [:a {:href "/console/media/upload" :class "con-btn con-btn--primary"} "+ Upload"]))))))

(defn media [{:keys [query-params path-params] :as ctx}]
  (if (and (= "pdf" (get query-params "category")) (not (:id path-params)))
    (render-documents ctx nil)
    (image-pane ctx)))

;; ---------------------------------------------------------------------------
;; Upload
;; ---------------------------------------------------------------------------

(defn upload-form [ctx]
  (con/page "Upload" (con/nav ctx :media)
            [:div {:class "con-single"}
             [:div {:class "con-list-head con-list-head--page"}
              [:h1 {:class "con-list-title"} "Upload"]
              [:a {:href "/console/media" :class "con-btn con-btn--quiet"} "Back to Media"]]
             [:p {:class "con-hint con-hint--block"}
              "Pictures or PDFs. Everything in one go gets the same type and date.
               You can change any of it afterwards."]
             [:form {:method "post" :action "/console/media/upload"
                     :class "con-form" :enctype "multipart/form-data"}
              (ui/anti-forgery-field)
              [:div {:class "con-details-grid con-details-grid--open"}
               [:div {:class "con-field con-field--wide"}
                [:label {:class "con-label"} "Files"]
                [:input {:type "file" :name "files" :multiple "true" :required "true"
                         :accept "image/*,.pdf,application/pdf" :class "con-input con-file"}]
                [:span {:class "con-hint"} "Pick as many as you like."]]
               (con/field {:label "Type" :hint "Choose a PDF type for newsletters and bulletins"}
                          (con/select-input {:name "category"} upload-kinds "photo"))
               (con/field {:label "Date" :hint "When a photo was taken, or the issue a PDF is for"}
                          [:input {:type "date" :name "taken_on" :class "con-input"}])
               (con/field {:label "Label" :hint "PDFs only — e.g. December 2026 Newsletter"}
                          (con/text-input {:name "label"}))
               (con/field {:label "Album" :hint "Pictures only — leave blank to file them later"}
                          (con/text-input {:name "album" :list "con-album-list"
                                           :placeholder "vbs-2026"}))]
              [:datalist {:id "con-album-list"}
               (for [{a :album} (media/albums ctx)] [:option {:value a}])]
              [:div {:class "con-editor-bar-right" :style "margin-top:18px;"}
               [:button {:type "submit" :class "con-btn con-btn--primary"} "Upload"]
               [:a {:href "/console/media" :class "con-btn con-btn--quiet"} "Cancel"]]]]))

(defn- uploaded-files
  "Ring gives one map for a single file and a vector for several."
  [params]
  (let [f (:files params)]
    (cond (map? f) [f] (sequential? f) (vec f) :else [])))

(defn upload [{:keys [params] :as ctx}]
  (let [album    (not-empty (str/trim (or (:album params) "")))
        chosen   (or (not-empty (:category params)) "photo")
        doc-type (when (str/starts-with? chosen "pdf:") (subs chosen 4))
        category (if doc-type "photo" chosen)
        label*   (not-empty (str/trim (or (:label params) "")))
        taken    (normalize/local-date->epoch (:taken_on params))
        files    (remove #(nil? (:tempfile %)) (uploaded-files params))
        ;; The file decides where it goes; the selector only says what it is.
        {pdfs true images false} (group-by (comp boolean pdf?) files)]
    (doseq [file pdfs]
      (upload-document! ctx file {:label     label*
                                  :category  (or doc-type "other")
                                  :file-date taken}))
    (doseq [file images]
      (let [label  (or (not-empty (:filename file)) "")
            meta   (cond-> {:category category}
                     (seq label) (assoc :label label)
                     album       (assoc :album album)
                     taken       (assoc :date (date-str taken)))
            result (cf/upload! ctx file meta)]
        (when-let [id (:id result)]
          (media/record! ctx {:id id :label label :album album :category category
                              :taken_on taken}))))
    {:status 303 :headers {"location" (cond
                                        (seq pdfs) "/console/media?category=pdf"
                                        album      (str "/console/media?album=" album)
                                        :else      "/console/media")}}))

;; ---------------------------------------------------------------------------
;; Writes
;; ---------------------------------------------------------------------------

(defn save [{:keys [params path-params] :as ctx}]
  (media/save! ctx (:id path-params)
               {:label    (str/trim (or (:label params) ""))
                :album    (str/trim (or (:album params) ""))
                :category (:category params)
                :alt_text (str/trim (or (:alt_text params) ""))
                :taken_on (normalize/local-date->epoch (:taken_on params))})
  {:status 303 :headers {"location" (str "/console/media/" (:id path-params)
                                         (qs (filters-of ctx)))}})

(defn delete [{:keys [path-params] :as ctx}]
  (media/delete! ctx (:id path-params))
  {:status 303 :headers {"location" "/console/media"}})

(defn sync-now [ctx]
  (media/sync! ctx)
  {:status 303 :headers {"location" "/console/media"}})

;; ---------------------------------------------------------------------------
;; The picker — what an editor's Image field opens
;; ---------------------------------------------------------------------------

(defn- fragment [form]
  {:status  200
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body    (hiccup/render form {:doctype? false})})

(defn- pick-grid [ctx q]
  (let [imgs (media/ls ctx {:q (not-empty q) :limit 120})]
    [:div {:id "con-imgpick-grid" :class "con-grid"}
     (if (seq imgs)
       (for [img imgs]
         [:button {:type "button" :class "con-tile"
                   :data-pick-id  (:id img)
                   :data-pick-url (media/url ctx (:id img) "public")
                   :title (or (not-empty (:label img)) (:id img))}
          [:img {:src (media/url ctx (:id img) "public") :alt "" :loading "lazy"
                 :class "con-tile-img"}]
          [:span {:class "con-tile-label"} (or (not-empty (:label img)) "Untitled")]])
       [:p {:class "con-imgpick-none"}
        (if (seq q) "Nothing matches." "No images yet — upload one.")])]))

(defn pick
  "The chooser's contents. Search is a live filter on the label: the input
  re-requests this fragment and swaps just the grid."
  [{:keys [query-params] :as ctx}]
  (let [q (get query-params "q")]
    (fragment
     (if (get query-params "grid")
       (pick-grid ctx q)
       [:div {:class "con-imgpick-dialog"}
        [:div {:class "con-imgpick-head"}
         [:input {:type "search" :name "q" :class "con-input" :placeholder "Search by label"
                  :autofocus "true" :autocomplete "off"
                  :hx-get "/console/media/pick?grid=1" :hx-trigger "input changed delay:250ms"
                  :hx-target "#con-imgpick-grid" :hx-swap "outerHTML"}]
         [:button {:type "button" :class "con-btn con-btn--quiet" :data-pick "close"} "Close"]]
        (pick-grid ctx q)]))))

(defn pick-upload
  "One file straight from an editor's Image field. Answers JSON — the field's
  script sets the hidden id and the preview from it, and the picture is indexed
  so it also turns up in Media and in the next chooser."
  [{:keys [params] :as ctx}]
  (let [file   (:file params)
        json   (fn [status m] {:status status
                               :headers {"Content-Type" "application/json"}
                               :body (json/generate-string m)})]
    (if-not (:tempfile file)
      (json 400 {:error "No file was sent"})
      (let [label  (or (not-empty (:filename file)) "")
            result (try (cf/upload! ctx file {:category "graphic" :label label})
                        (catch Exception e {:error (.getMessage e)}))
            id     (:id result)]
        (if id
          (do (media/record! ctx {:id id :label label :category "graphic"})
              (json 200 {:id id :url (media/url ctx id "public")}))
          (json 502 {:error (or (:error result) "Cloudflare did not accept the image")}))))))

;; ---------------------------------------------------------------------------

(def module
  {:biff.ring/routes
   [["/console/media" {:middleware [[wrap-signed-in]]}
     ["" {:get media :name ::media}]
     ["/upload" {:get upload-form :post upload :name ::upload :conflicting true}]
     ["/sync" {:post sync-now :name ::sync :conflicting true}]
     ["/pick" {:get pick :name ::pick :conflicting true}]
     ["/pick/upload" {:post pick-upload :name ::pick-upload :conflicting true}]
     ["/doc/:id" {:get document-page :post save-document :name ::document :conflicting true}]
     ["/doc/:id/delete" {:post delete-document :name ::delete-document :conflicting true}]
     ["/:id" {:get media :post save :name ::one :conflicting true}]
     ["/:id/delete" {:post delete :name ::delete :conflicting true}]]]})
