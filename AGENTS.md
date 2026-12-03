# Working in Grain

**Every change starts and ends with Allium.** This applies to code, tests,
documentation, configuration, and agent instructions.

1. **Start with Allium.** Before editing, find the relevant behavioural
   contract in the [component spec index](docs/allium-specs.md). Read it and
   identify what the change must establish or preserve.
   For new or changed behaviour, use `elicit` or `tend` to capture the intent
   in the spec first. Use `propagate` to derive tests and confirm that a test
   for a new obligation fails before implementing it.
2. **End with Allium.** Revisit those obligations against the final diff.
   For behavioural work, run the relevant tests and use `weed` to reconcile
   the spec, tests, and implementation. Run `allium check <path>` and
   `allium analyse <path>` on the affected specs. Report what was verified
   and any unresolved findings.

For maintenance work with no observable behaviour change, apply the same
opening and closing review. Identify the contract being preserved, or record
why no domain contract applies, and verify that conclusion against the diff.
