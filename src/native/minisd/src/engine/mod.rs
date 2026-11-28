//! [PARALLEL_TOOL_ENGINE_SPEC §5.2] Native Rust Reactive DAG Tool Engine.
//!
//! Provides zero-barrier, hierarchical reader-writer scheduling and streaming
//! parallel execution over Tokio concurrency pools for native daemon tools.
//!
//! [W0-dead-weight] executor.rs and scheduler.rs are removed: their only
//! consumers (engine/plan, tools/batch_call) had zero Kotlin callers — the
//! live scheduling is Kotlin ToolScheduler/AgentConcurrency. keys.rs stays
//! (files.rs path resolution + classification), types.rs stays (keys dep).

pub mod keys;
pub mod types;

pub use keys::{classify_tool, keys_overlap, normalize_resource_path};
pub use types::{ToolCallNode, ToolCallResult, ToolCallSpec, ToolEffect, ToolPool};
pub mod files;
