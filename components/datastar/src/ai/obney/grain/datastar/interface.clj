(ns ai.obney.grain.datastar.interface
  "Public API for Grain's Datastar integration.

   Most consumers only need `routes` (auto-generates shim + stream routes from
   query metadata, with optional auth-redirect and gate interceptors) and
   `action-handler` (processes commands from Datastar @post).
   The lower-level functions (`stream-view`, `shim-page`, `patch-elements`,
   `patch-signals`, `auth-redirect-interceptor`, `gate-interceptor`) are
   available for custom route wiring.

   See `ai.obney.grain.datastar.core` namespace docstring for architecture overview."
  (:require [ai.obney.grain.datastar.core :as core]))

(defn stream-view
  "Interceptor factory. Opens an SSE that streams `:datastar/hiccup` from a query.

   Three modes, selected automatically:
   - **Event-driven**: when `:event-types` is non-empty before exclusions AND `:event-pubsub` is in
     context — re-renders only when relevant domain events fire. POST requests
     update the existing SSE's signals without opening a new connection.
   - **Polling**: when `:fps` > 0 — re-renders on a timer.
   - **One-shot**: when `:fps` is 0 or nil — renders once and closes.

   opts keys:
     :fps            — frames per second for polling mode (default 0, ignored in event-driven)
     :heartbeat-delay — SSE heartbeat interval in seconds (default 10)
     :event-types    — set of event type keywords to subscribe to
     :exclude-events — event types to subtract from :event-types (default #{})
                       Excluding all keeps the live stream available for signals.
     :debounce-ms    — ms to wait before re-rendering after an event (default 50)
     :event-type-filters — optional nonempty vector of branches for selected subscribed types.
                       Each branch names a nonempty :types set and supplies :tags, a
                       :when predicate (fn [context event] ...), or both. Tags are
                       checked first. All supplied conditions in one branch must pass.
                       Any matching branch admits the event once. Unlisted subscribed
                       types still pass the per-type check.
     :event-tags     — {:tag-key :query-key-or-context-path} requires all tags;
                       a vector of nonempty maps matches any map. nil/{} are
                       unfiltered; [] matches nothing. Missing values never match.
                       Values follow the latest query signals. A stream with a tenant ID
                       accepts only that tenant’s events. Exclusions affect refresh triggers only."
  [context query-name opts]
  (core/stream-view context query-name opts))

(defn shim-page
  "Interceptor factory. Returns an HTML shell that boots Datastar JS and opens
   an SSE connection to `stream-path` via `@get` (or `@post`).

   Generates a unique nonce per page load so multiple tabs get independent SSE
   streams. The nonce is emitted as a Datastar signal so it's included in every
   request automatically, and appended to the stream URL as a query param.

   Path parameters in `:stream-path` (e.g., `:item-id` in `\"/items/:item-id/__stream\"`)
   are automatically resolved from the request's `:path-params` map.

   opts keys:
     :title         — HTML <title> (default \"Grain App\")
     :stream-path   — SSE endpoint path (e.g., \"/my-page/__stream\")
     :stream-method — \"get\" (default) or \"post\"
     :head          — extra <head> hiccup or (fn [] hiccup)
     :page-meta     — (fn [{:keys [request result]}] {:title string :head hiccup}).
                      Overrides the title and appends head content for this request.
                      A shell supplies nil for result.
     :body          — extra <body> hiccup (rendered before the #app div)
     :html-attrs    — attributes for the <html> element
     :action-path    — command endpoint emitted as __grainAction (default /actions)
     :datastar-url  — CDN URL for Datastar JS (default RC.7)"
  [opts]
  (core/shim-page opts))

(defn action-handler
  "Interceptor factory. Parses a command from Datastar signals (POST body),
   executes it via the command processor, and returns the result as an SSE event.

   On success: sends `datastar-patch-signals` with `:datastar/signals` from the
   command result (e.g., `{:__toast \"Saved\"}`).
   On failure: sends `datastar-patch-signals` with `:error` and optional `:fieldErrors`.
   On unauthorized: sends `datastar-patch-signals` with `{:error \"Unauthorized\"}`.

   The returned Pedestal context includes `:grain/command` and
   `:grain/command-result`, matching Grain's command request handlers. App
   `:leave` interceptors can inspect these keys; use `anomaly?` on
   `:grain/command-result` to distinguish failures from successful command
   results."
  [context opts]
  (core/action-handler context opts))

(defn render-html
  "Render a hiccup data structure to an HTML string."
  [hiccup]
  (core/render-html hiccup))

(defn patch-elements
  "Build a `datastar-patch-elements` SSE event map from an HTML string.

   opts keys:
     :selector — CSS selector to patch (default: Datastar's default, usually #app)
     :mode     — :inner (default) or :outer (replaces the element itself)"
  [html opts]
  (core/patch-elements html opts))

(defn patch-signals
  "Build a `datastar-patch-signals` SSE event map from a signal map.

   opts keys:
     :only-if-missing — when true, only sets signals that don't already exist on the client"
  [signals opts]
  (core/patch-signals signals opts))

(defn page-path
  "Resolve a registered Datastar query keyword to its page path.

   `params` may include `:path-params` and `:query-params`."
  ([query-name query-registry]
   (core/page-path query-name query-registry))
  ([query-name params query-registry]
   (core/page-path query-name params query-registry)))

(defn stream-path
  "Resolve a registered Datastar query keyword to its generated stream path.

   `params` may include `:path-params` and `:query-params`."
  ([query-name query-registry]
   (core/stream-path query-name query-registry))
  ([query-name params query-registry]
   (core/stream-path query-name params query-registry)))

(defn auth-redirect-interceptor
  "Interceptor factory. Checks authorization and redirects with 302 when the
   user is unauthenticated or unauthorized. Reads auth claims from
   `[:grain/additional-context :auth-claims]`.

   Auto-generated by `routes` when `:datastar/auth-redirect` is in the defaults
   map. Available here for consumers who need it on manually-wired routes.

   opts:
     :authorized?      — predicate fn, receives {:auth-claims claims}
     :unauthenticated  — redirect path when no claims (e.g. \"/auth/sign-in\")
     :unauthorized     — redirect path when unauthorized (e.g. \"/dashboard\")"
  [opts]
  (core/auth-redirect-interceptor opts))

(defn gate-interceptor
  "Interceptor factory. Calls a check function with the grain context merged
   with per-request auth claims. Redirects with 302 on falsy result.

   Auto-generated by `routes` when a query declares `:datastar/gate`.
   Available here for consumers who need it on manually-wired routes.

   context   — grain system context (event store, cache, etc.)
   gate-opts:
     :check    — (fn [context] boolean)
     :redirect — path to redirect to on failure"
  [context gate-opts]
  (core/gate-interceptor context gate-opts))

(def parse-datastar-signals
  "Interceptor that extracts Datastar signals from the request and merges them
   into `:query-params`. Handles both GET (`?datastar={...}` query param) and
   POST (JSON body, wrapped or flat). Auto-included by `routes` on all generated
   routes — only needed when wiring routes manually."
  core/parse-datastar-signals)

(defn routes
  "Scan the query registry for entries with `:datastar/path` metadata and generate
   Pedestal routes. Each query produces three routes:

     1. GET  `/path`           — Page document that boots Datastar
     2. GET  `/path/__stream` — SSE connection (reuses existing session if nonce matches)
     3. POST `/path/__stream` — Signal updates on existing SSE (Datastar's `@post`)

   (routes context {} {:datastar/initial-render :html}) includes authorized
   query content in every generated page GET. The default :shell defers the
   first query until the stream opens. This setting applies to the whole route table.
   The :page-meta shim option receives the request and the authorized query result.
   HTML results may include :datastar/status. A not-found anomaly returns HTTP 404.

   Event-driven queries inherit event types from :grain/read-models. Use
   :datastar/exclude-events to remove topics, :datastar/event-tags to filter all
   remaining types, and :datastar/event-type-filters to narrow selected types
   with :tags or :when. See stream-view for the branch syntax.

   A :datastar/refresh-key function can trigger a rerun independently of domain
   events. The stream samples it on wakeup, including after 30 seconds idle,
   and reruns the authorized query when the value changes.

   Optional `overrides` map merges additional metadata per query-name, e.g.:
     {::my-query {:datastar/fps 2 :datastar/interceptors [auth-interceptor]}}

   Optional `defaults` map applies to all generated routes:
     {:datastar/shim-opts {:head (fn [] hiccup)    ;; default <head> content
                           :html-attrs {:lang \"en\"} ;; default <html> attributes
                           :datastar-url \"...\"}     ;; override Datastar CDN URL
      :datastar/initial-render :html                 ;; render query in the first response
      :datastar/action-path \"/actions\"              ;; command endpoint for __grainAction
      :datastar/heartbeat-delay 1                    ;; SSE heartbeat seconds (default 10)
      :datastar/auth-redirect {:unauthenticated \"/sign-in\"  ;; 302 when no claims
                                :unauthorized \"/dashboard\"}} ;; 302 when role mismatch
   Per-query `:datastar/shim-opts` (from registry or overrides) take precedence.
   Likewise a per-query `:datastar/heartbeat-delay` overrides the default. Lower
   the heartbeat to cap live-update latency on iOS Safari behind an HTTP/2 edge,
   where WebKit defers small streamed patches until the next bytes (the heartbeat)
   arrive; see datastar.allium's `config heartbeat_interval`.
   Auth-redirect interceptors are auto-generated from each query's `:authorized?`
   predicate. Public queries (where `(authorized? {})` returns truthy) are skipped.

   Queries may also declare `:datastar/gate {:check fn :redirect path}` for
   context-dependent guards (e.g., shift-ready checks). The adapter builds the
   interceptor at route time, passing the grain context to `:check` at request time.
   If `:redirect` is omitted, falls back to `:unauthorized` from auth-redirect defaults."
  ([context] (core/routes context))
  ([context overrides] (core/routes context overrides))
  ([context overrides defaults] (core/routes context overrides defaults)))
