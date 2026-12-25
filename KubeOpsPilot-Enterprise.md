# KubeOpsPilot Enterprise — Product Vision & Build Plan

## The Problem

When a production Kubernetes service fails at 2am, an on-call engineer faces:

- **Fragmented signals** — logs in Kubernetes, traces in Jaeger, code in GitHub, past fixes in someone's head
- **Generic AI tools** — ChatGPT/Copilot don't know your codebase, your infrastructure, or your incident history
- **Alert fatigue** — most monitoring tools tell you *what* broke, not *why* or *how to fix it*
- **Tribal knowledge loss** — the engineer who fixed the same issue 6 months ago is on vacation

**The result:** MTTR (Mean Time To Resolution) is dominated by the time to gather context, not the time to apply the fix.

---

## The Solution

A self-hosted, **codebase-aware AI SRE copilot** that:

1. Detects errors in Kubernetes services in real time
2. Reads the **actual source code** from your Git repository
3. Correlates errors across services using **distributed traces** (OpenTelemetry + Jaeger)
4. Searches your **incident history** using RAG to find previous fixes
5. Surfaces the exact **Git commit** that introduced the regression
6. Delivers a structured diagnosis: root cause, affected services, recommended fix, relevant past incident

### The Difference in Practice

**Without KubeOpsPilot:**
> "Database connection timeout — check your connection pool settings"

**With KubeOpsPilot:**
> "This is a simulated error. `OrderController.java:42` has an intentional `if (id % 2 == 0)` check that throws RuntimeException regardless of DB state. Introduced in commit `a3f9c12` on 2026-12-24. No real database issue — this is a test scenario added for chaos engineering. Similar pattern was flagged in incident #12 on 2026-11-15, resolved by adding a circuit breaker."

---

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                        KubeOpsPilot v2                         │
│                                                                 │
│  ┌──────────────────┐   ┌────────────────────┐                 │
│  │  Signal Layer    │   │   Knowledge Layer  │                 │
│  │                  │   │                    │                 │
│  │  kubectl logs    │   │  ChromaDB          │                 │
│  │  Jaeger traces   │──▶│  ├── Source code   │                 │
│  │  K8s events      │   │  ├── Past incidents│                 │
│  │  Git API         │   │  ├── Git commits   │                 │
│  │  Metrics         │   │  └── Runbooks      │                 │
│  └──────────────────┘   └────────┬───────────┘                 │
│                                  │                             │
│                         ┌────────▼───────────┐                 │
│                         │   Reasoning Layer  │                 │
│                         │                    │                 │
│                         │  Context Builder   │                 │
│                         │  ├── Trace context │                 │
│                         │  ├── Code context  │                 │
│                         │  ├── Incident RAG  │                 │
│                         │  └── Git blame     │                 │
│                         └────────┬───────────┘                 │
│                                  │                             │
│                         ┌────────▼───────────┐                 │
│                         │   LLM Layer        │                 │
│                         │                    │                 │
│                         │  Ollama            │                 │
│                         │  qwen2.5:14b       │                 │
│                         │  (self-hosted)     │                 │
│                         └────────┬───────────┘                 │
│                                  │                             │
│                         ┌────────▼───────────┐                 │
│                         │   Output Layer     │                 │
│                         │                    │                 │
│                         │  Structured RCA    │                 │
│                         │  Fix suggestion    │                 │
│                         │  Commit reference  │                 │
│                         │  Incident store    │                 │
│                         └────────────────────┘                 │
└─────────────────────────────────────────────────────────────────┘
```

---

## 5 Layers — Build Order

### Layer 1 — Signal Collection ✅ Done

Real-time collection from Kubernetes and observability stack.

| Signal | Source | Status |
|---|---|---|
| Pod logs | kubectl | ✅ |
| Distributed traces | Jaeger + OTel | ✅ |
| K8s events | kubectl | ✅ |
| Pod status / restarts | kubectl | ✅ |
| CPU / memory | kubectl top | ✅ |

---

### Layer 2 — Source Code Context 🔜 Next

Given a stack trace, fetch and inject the **exact source code** into the AI prompt.

**Input:**
```
java.lang.RuntimeException: Database connection timeout
  at OrderController.getOrder(OrderController.java:42)
```

**What we build:**
- Parse stack traces to extract `ClassName.java:lineNumber`
- Map class name → GitHub file path using package structure
- GitHub API → fetch file content → extract ±10 lines around the error line
- Inject into LLM prompt: "Here is the code at the failing line"

**Result:** AI reads the actual code, not just the error message.

---

### Layer 3 — RAG with ChromaDB 🔜

Semantic search over your codebase, past incidents, and runbooks.

**What we index:**
1. **Source code** — all Java files chunked by method, embedded with `nomic-embed-text`
2. **Past incidents** — every resolved error stored as `{error, root_cause, fix, commit, timestamp}`
3. **Git commits** — commit messages + diffs embedded for regression detection
4. **Runbooks** — markdown documents describing known failure modes

**What happens at diagnosis time:**
1. New error arrives → embed the error text
2. Semantic search ChromaDB for similar past incidents
3. Retrieve top-3 matches: "We fixed this before by..."
4. Inject retrieved context into LLM prompt

**Result:** AI says "We've seen this before — incident #12, fixed by X"

---

### Layer 4 — Git Commit Analysis 🔜

Automatically find the commit that introduced a regression.

**What we build:**
- GitHub API → fetch last N commits with file diffs
- When error appears: compare error timestamp vs commit timestamps
- If the broken file was changed in a recent commit → flag it
- Show the diff: "This line was changed in commit `abc123` by Krishna 2 hours ago"

**Result:** "The bug was introduced at 14:32 when commit `abc123` changed `OrderController.java:42`"

---

### Layer 5 — Agentic Diagnosis Loop 🔜

AI takes multiple steps autonomously before delivering the final answer.

**Current flow (passive):**
```
User clicks Errors → AI gets logs → AI responds
```

**Agentic flow:**
```
User clicks Errors
  → AI sees error in order-service
  → AI: "I need to check inventory-service too" → fetches logs
  → AI: "I see a traceId — let me get the full distributed trace" → queries Jaeger
  → AI: "Let me check what changed recently in this file" → queries Git
  → AI: "Let me search for similar past incidents" → queries ChromaDB
  → AI synthesizes all signals → delivers structured RCA
```

---

## Technology Stack

| Component | Technology | Reason |
|---|---|---|
| Orchestration | Kubernetes (minikube → EKS) | Production deployment target |
| Tracing | OpenTelemetry + Jaeger | Industry standard, already implemented |
| Vector DB | ChromaDB | Simple, Python-native, runs locally |
| Embeddings | `nomic-embed-text` via Ollama | Free, local, high quality |
| LLM | `qwen2.5:14b` via Ollama | Self-hosted, no API cost |
| Git integration | PyGitHub (GitHub REST API) | Fetch files, commits, diffs |
| Source indexer | LangChain text splitter | Chunk Java/Python files for embedding |
| Backend | FastAPI (Python) | Already the KubeOpsPilot base |
| Frontend | Vanilla JS (existing UI) | Extend, don't rewrite |
| Incident store | ChromaDB collection | Persistent, searchable |

---

## Target Diagnosis Output (JSON)

```json
{
  "summary": "Simulated DB timeout in OrderController — not a real database issue",
  "root_cause": {
    "service": "order-service",
    "file": "OrderController.java",
    "line": 42,
    "code_snippet": "if (id % 2 == 0) { throw new RuntimeException(...) }",
    "explanation": "Even order IDs deliberately throw an exception — test scenario"
  },
  "saga_impact": "Only affects GET /orders/{even-id} — POST /orders saga unaffected",
  "severity": "Low",
  "distributed_trace": {
    "trace_id": "74efd1da58c66485...",
    "services_involved": ["order-service"],
    "span_count": 1
  },
  "past_incidents": [
    {
      "incident_id": "INC-012",
      "similarity": 0.94,
      "summary": "Same simulated error pattern",
      "fix": "Identified as intentional — no action needed",
      "commit": "a3f9c12"
    }
  ],
  "git_context": {
    "last_changed": "2026-12-24 14:32",
    "commit": "a3f9c12",
    "author": "Krishna",
    "diff_summary": "Added /orders/{id} endpoint with intentional failure for even IDs"
  },
  "recommended_action": "No fix needed — this is a chaos engineering scenario."
}
```

---

## Competitive Landscape

| Product | What it does | What's missing |
|---|---|---|
| Datadog AI | Anomaly detection, basic RCA | No codebase awareness, cloud-only, expensive |
| PagerDuty Copilot | Incident summarization | No source code context, no RAG |
| GitHub Copilot | Code completion | Not connected to production signals |
| AWS DevOps Guru | Anomaly detection | No LLM reasoning, no cross-service correlation |
| **KubeOpsPilot** | All of the above, self-hosted | **This is the gap** |

**The moat:** No existing tool combines real-time Kubernetes signals + distributed traces + live source code + incident memory in a single self-hosted, open-source-first product.

---

## Milestones

| Phase | What | Outcome |
|---|---|---|
| **Phase 0** ✅ | Signal collection, OTel tracing, Jaeger, error injection | Working diagnostic UI |
| **Phase 1** 🔜 | Source code context from GitHub | AI reads real code, not just error messages |
| **Phase 2** 🔜 | ChromaDB + embeddings + incident memory | AI remembers past fixes |
| **Phase 3** 🔜 | Git commit analysis + blame | AI finds the regression commit |
| **Phase 4** 🔜 | Agentic multi-step diagnosis | AI acts autonomously across services |
| **Phase 5** 🔜 | Structured JSON output + API | Consumable by other tools, webhooks, Slack |
| **Phase 6** 🔜 | Multi-cluster, multi-repo support | Enterprise scale |

---

## What Makes This Enterprise-Grade

1. **Self-hosted** — no data leaves your infrastructure
2. **Model agnostic** — swap Ollama for GPT-4, Claude, or Bedrock with one config change
3. **Git-native** — works with GitHub, GitLab, Bitbucket
4. **Language agnostic** — Java today, Python/Go/Node tomorrow
5. **Kubernetes-native** — runs as a pod, talks to the cluster from inside
6. **Incremental** — each layer adds value independently

---

*Last updated: December 2026*
*Current state: Phase 0 complete — Phase 1 starts next*
