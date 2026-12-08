# Packages

Add the packages you need to `:deps` in `deps.edn`. Each uses
`obneyai/<package>` and `:deps/root "projects/<package>"` at the same Git SHA.
For example:

```clojure
obneyai/grain-core-v2
{:git/url "https://github.com/ObneyAI/grain.git"
 :git/sha "00e9889a599a1cf7bbe729ff4797225c32246480"
 :deps/root "projects/grain-core-v2"}
```

## grain-core-v2

Core components for [event-sourced applications](core-concepts.md).

### Upgrading the HTTP server

Grain uses Pedestal 0.8.5 with Jetty 12.0.36. Run the server on Java 17 or
later. Grain's CI uses Java 21. Existing `io.pedestal.http` service maps and
interceptor configuration work with this release, with upstream deprecation
warnings. [Pedestal's Jetty reference](https://pedestal.io/pedestal/0.8/reference/jetty.html)

Pedestal's default Sawtooth router gives literal paths precedence over path
parameters. The `_method` override applies only to POST requests and can no
longer select GET, HEAD, or OPTIONS. [Pedestal 0.8.5 changelog](https://github.com/pedestal/pedestal/blob/0.8.5/CHANGELOG.md)

## grain-control-plane

[Distributed coordination](distributed-coordination.md) for multi-node deployments.

## grain-datastar

Server-rendered UIs with [Datastar](datastar.md).

## grain-code-agent-tools

[Development tools](code-agent-tools.md) for inspecting a running Grain app over nREPL.

## grain-event-model

[Event Model](event-model.md) registration and validation.

## grain-event-store-postgres-v3

Postgres backend for the [v3 event store](event-stores.md).

## grain-event-store-sqlite-v3

Embedded SQLite backend for the [v3 event store](event-stores.md#sqlite).

## grain-mulog-aws-cloudwatch-emf-publisher

[CloudWatch EMF publisher](../components/mulog-aws-cloudwatch-emf-publisher/README.md) for μ/log.

## Deprecated Packages

| Package | Replacement |
| --- | --- |
| grain-core | grain-core-v2 |
| grain-event-store-postgres-v2 | grain-event-store-postgres-v3 |
| grain-dspy-extensions | None (deprecated) |
