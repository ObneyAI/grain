# Grain

Grain is a constrained expression space or domain specific language for building event sourced systems with a uniform architecture.

## Why Grain?

Grain exists to eliminate variance in how an information system is constructed. 

Whether it's humans writing the code or AI, Grain enforces a single architectural paradigm and eliminates architectural drift as an error category. This is required in order to use AI to generate prolific amounts of source code for applications that have to act as a system of record and survive for 5 to 10 years or longer. 

Without this, there is too much variance in how both humans and AI build information systems over time and this leads to the classic feeling of "We need re-write the system because no one can understand or work with it anymore" or in the AI era "This system has drifted too far from the original design and I don't understand how it works anymore."

Grain solves this problem end-to-end for information systems (a specific category of software) by providing a constrained grammar designed to eliminate novelty in the building process and act as a rock bottom floor that constrains the decision space of both humans and AI.

## What is the paradigm?

The paradigm is CQRS and Event Sourcing.

This combination of approaches has the effect of enabling a long lived information system to be flexible and tolerant to change over time. As a system built this way matures, it naturally leads to the executable code artifact, that is the implmentation, to become more self-describing, more declarative, and an unignorable ambient signal that AI attends to when working on an application.

The reason that Event Sourcing is a better paradigm for this AI future than classic approaches which rely on mutable point-in-time relational databases and object oriented programming are myriad and the reader is encouraged to go look into this.

# Grain's Grammar

Grain's grammar was not invented by us, we delegate out to [Event Modeling](https://eventmodeling.org/posts/what-is-event-modeling/) by [Adam Dymitruk](https://www.linkedin.com/in/eventmodeling/). In this way, we inherit the ability to express any information system and we stand on the shoulder of those who have come before us, which is usually preferable to inventing new methods without cause.

Grain makes this grammar executable with a small set of declarative macros. Given that Grain is built with Clojure, we've essentially extended Clojure and specialized it for this purpose with these macros. This is what makes Grain a true Domain Specific Language for solving this kind of problem. The added benefits of choosing Clojure are too many to convey in any one place. It's a language designed for building information systems and reducing incidental complexity, so it has every primitive that we could ever need as a platform.

> Full documentation with code examples: [docs/core-concepts.md](docs/core-concepts.md)

- `defcommand` — Commands are the C in CQRS. A command is a request to change the state of the system. It makes decisions and enforces business logic and invariants and produces zero or more events.
- `defquery` — Queries are the Q in CQRS. Q query is a composition of domain data by way of Read Models that serves a screen or some other surface that users both human and automated interact with.
- `defreadmodel` — Read Models are reductions over event streams that project the current state of the world resulting in a perspective about a set of facts that occurred over time. Concretely, these tend to be domain entities constructed by way of business logic. If you're coming from the relational database paradigm, Read Models tend to be like your tables with rows and columns, except that in Event Sourced systems, entities are emergent, rather than determined upfront.
- `defprocessor` — Todo Processors are reactive background automations. They can watch for events that they are interested in and then react, usually this means executing Commands.
- `defperiodic` — Periodic Tasks can be thought of as cron job triggers. They can emit an event on a schedule and they will always be paired with a Todo Processor that actually handles the work.
- `defschemas` - Schemas force us to declare the shape of all the data in a Grain application.
- `defevent` — Events are immutable facts recorded in the event store, from which the current state of the world can always be projected or re-projected. `defevent` optionally registers an event type's payload schema, documentation, and history contract, while `->event` constructs event instances. Bounded history remains inert until an operator explicitly activates the matching policy.

## Getting Started

Add to your `deps.edn`:

```clojure
obneyai/grain-core-v2
{:git/url "https://github.com/ObneyAI/grain.git"
 :git/sha "92079e491012b88ce6b04bf77b2e5d65bf393c5e"
 :deps/root "projects/grain-core-v2"}
```

See `bases/example-base` and `components/example-service` for a complete example application. Run `development/src/example_app_demo.clj` to start and interact with the example system.

For multi-instance deployments, add the [control plane](docs/distributed-coordination.md) package.

### Specifications and agent workflow

Grain projects keep two complementary specifications: [Allium](https://github.com/juxt/allium)
for observable behaviour and Grain [Event Models](docs/event-model.md) for CQRS
service topology. Install Allium separately, then install this repository's
`grain` plugin or its portable skills:

```sh
npx skills add juxt/allium
npx skills add ObneyAI/grain
```

Claude Code and Codex plugin manifests are included at the repository root. Use
`/grain` as the composed entry point; it delegates behavioural phases to Allium
and adds topology, runtime, and trace-link verification.

## Example App: Grain Todo List

[`grain-todo-list`](https://github.com/ObneyAI/grain-todo-list) is a compact teaching app for learning how to build with Grain. It demonstrates command handlers, event schemas, read models, query handlers, todo processors, periodic tasks, server-rendered Datastar UI, auth/session flow, and Integrant system composition in a small Clojure project.

The app repository includes its own [README](https://github.com/ObneyAI/grain-todo-list/blob/main/README.md), agent notes in [`AGENTS.md`](https://github.com/ObneyAI/grain-todo-list/blob/main/AGENTS.md), and a deeper architecture reference in [`doc/pattern-compendium.md`](https://github.com/ObneyAI/grain-todo-list/blob/main/doc/pattern-compendium.md).

## Packages

> Full package details and deps.edn snippets: [docs/packages.md](docs/packages.md)

| Package | Summary |
| --- | --- |
| **grain-core-v2** | Multi-tenant CQRS/Event Sourcing with in-memory event store, event definitions, opt-in retention, and event tailing |
| **grain-control-plane** | Distributed coordination — coordinator election, tenant leases, routing |
| **grain-datastar** | Reactive server-rendered UIs with [Datastar](https://data-star.dev/) over SSE, including distributed live updates |
| **grain-code-agent-tools** | Dev-only nREPL tools for coding agents working against live Grain apps |
| **grain-event-model** | Service-area Event Model registration and production boot validation |
| **grain-event-store-postgres-v3** | Multi-tenant Postgres backend with RLS, per-tenant advisory locks, Fressian serialization, and atomic bounded compaction |
| **grain-event-store-sqlite-v3** | Embedded single-process backend — WAL mode, tenant-scoped events with indexed tag filtering, Fressian serialization, and atomic bounded compaction |
| **grain-mulog-aws-cloudwatch-emf-publisher** | AWS CloudWatch metrics & dashboards |

## Multi-Tenancy

Every event-store operation is scoped to a `:tenant-id`, and the Postgres backend enforces isolation with Row-Level Security and per-tenant advisory locks. Start with an in-memory event store for quick iteration, then swap in SQLite for embedded single-process deployments or Postgres for multi-instance — a single line change either way.

For multi-instance deployments, an opt-in control plane coordinates tenant assignment across nodes using event-sourced leases — no external coordination service required.

## Event Definitions and Retention

> Full documentation: [docs/event-definitions-and-retention.md](docs/event-definitions-and-retention.md)

`defevent` registers an event's payload schema, description, and history contract while leaving `->event` construction unchanged. History is complete by default. A bounded policy is fail-closed and takes effect only after its exact value is durably activated; retention-capable v3 stores compact bounded batches atomically and append an eternal receipt. Unregistered events, transaction markers, and policies that do not match the loaded definition are never compacted.

## Distributed Coordination

> Full documentation: [docs/distributed-coordination.md](docs/distributed-coordination.md)

The `grain-control-plane` package provides coordinator election, tenant lease management, and tenant-aware routing — all event-sourced on the shared Postgres event store. No external coordination service required.

## Datastar (Reactive UI)

> Full documentation: [docs/datastar.md](docs/datastar.md) | UI DSL: [docs/datastar-ui.md](docs/datastar-ui.md)

To serve readable HTML on the first request, set `:datastar/initial-render :html` once in the shared `ds/routes` defaults. The stream reads current state when it connects and delivers subsequent updates. [First render in the page response](docs/datastar.md#first-render-in-the-page-response)

Grain renders Hiccup as HTML and streams it over SSE to [Datastar](https://data-star.dev/) pages. An event-driven query inherits its read models’ event types. Use `:datastar/event-type-filters` when some of those types should rerun the query only for the entity being viewed. In multi-node deployments, the event tailer delivers shared-store events to the node holding the stream. [Event subscription filters](docs/datastar.md#event-subscription-filters)

## Code Agent Tools

> Full documentation: [docs/code-agent-tools.md](docs/code-agent-tools.md)

The `grain-code-agent-tools` package provides dev-only nREPL tools for coding agents working against a live Grain app. Agents can inspect registered commands, queries, read models, processors, periodic triggers, schemas, projections, events, and runtime diagnostics as plain EDN, then validate payloads against the schema registry before invoking commands or queries.

## Status

Grain is MIT licensed. We use it in production, but it's actively evolving. The core CQRS/Event Sourcing components are stable. The control plane is new and under active development.

## Media and Resources

### Grain Sessions

This seven-part series walks through the Grain Todo List example app.

- [Episode 1](https://youtu.be/tO--joFrYUE)
- [Episode 2](https://youtu.be/plMAG4FASdk)
- [Episode 3](https://youtu.be/weAsNioiEnI)
- [Episode 4](https://youtu.be/XRo49q6yCeo)
- [Episode 5](https://youtu.be/JdQtSLHoCQk)
- [Episode 6](https://www.youtube.com/watch?v=DapS58hBSI0)
- [Episode 7](https://www.youtube.com/watch?v=kb7Qc_nafng)

### More Information

- **Docs**: [Core Concepts](docs/core-concepts.md) | [Event Definitions and Retention](docs/event-definitions-and-retention.md) | [Event Model](docs/event-model.md) | [Allium Specs](docs/allium-specs.md) | [Distributed Coordination](docs/distributed-coordination.md) | [Datastar](docs/datastar.md) | [Datastar UI](docs/datastar-ui.md) | [Code Agent Tools](docs/code-agent-tools.md) | [Packages](docs/packages.md)
- **Examples**: [`grain-todo-list`](https://github.com/ObneyAI/grain-todo-list), `bases/example-base`, `components/example-service`, `development/src/example_app_demo.clj`
- **Talks**: [*Building Simple Systems in the World of Natural Language Programming*](https://youtu.be/YKFxDDtfJVI?si=RJOkPD156OHZFSX9) (Clojure/Conj 2026) | [*Agentic Workflows with Grain*](https://www.youtube.com/watch?v=hvchFTa5z0I) (Scicloj #11, Sep 2025) | [*Practicing Grain*](https://www.youtube.com/watch?v=IUzXfvOH2t0) (Scicloj #12, Oct 2025)
- **Interview**: [*Why Lisp Thrives In The Age Of AI*](https://youtu.be/WhXPEmdNRpA?si=ZhZfyWeOCEFxnzt1) (Developer Voices, Nov 2026)
- **Slack**: [#grain](https://clojurians.slack.com/archives/C099K3D7XRV) on Clojurians
- **Issues**: [GitHub Issues](https://github.com/ObneyAI/grain/issues)
