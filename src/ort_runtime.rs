use std::path::Path;

use anyhow::Result;
use once_cell::sync::OnceCell;
use ort::environment::Environment;

// ONNX Runtime allows one environment per process, even after sessions drop.
static ENVIRONMENT: OnceCell<Environment> = OnceCell::new();

pub(crate) fn environment(library: &Path) -> Result<&'static Environment> {
    ENVIRONMENT.get_or_try_init(|| Ok(ort::init_from(library)?.with_name("voxflow").build()?))
}
