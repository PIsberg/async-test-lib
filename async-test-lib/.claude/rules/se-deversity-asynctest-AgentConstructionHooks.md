---
paths: ["**/AgentConstructionHooks.java"]
---

<!-- VIBETAGS-START -->
# Rules for AgentConstructionHooks

## Contract-Frozen Signature
- **Constraint**: You may change internal logic, but MUST NOT modify the method name, parameters, return type, or checked exceptions.
- **Reason**: Called from bytecode the agent inserts, not from source: ConstructionWeaver matches these method names and erased signatures at weave time, so none can change independently of it. These are inserted calls, not substitutions: there is no original operation to perform, and each must hand back exactly what the stack held (linkedHashMapAccessOrder returns its argument unchanged, or the constructor would build a map in the wrong order), except futureTaskAround, which may hand back a Runnable that runs the task (#2299). They run inside user constructors, so they must never throw. constructorReturned and constructorResumed run for every object any woven class builds: while no construction is tracked they must stay a check of an empty map, with no allocation and no stack walk. completableFutureConstructed runs for every new CompletableFuture() in woven code and must cost one context lookup outside a run (#1054); so must completableFutureConstructedIn and completableFutureReturned, which run for every future built in, and everything returned from, a woven method declared to return a future (#1741), or one that returns Object and builds a future (#1804).
<!-- VIBETAGS-END -->
