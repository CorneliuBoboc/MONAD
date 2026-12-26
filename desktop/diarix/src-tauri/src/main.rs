#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::collections::HashMap;
use std::{
    fs::{self, File},
    io::{BufReader, Read},
    path::{Path, PathBuf},
    process::Command,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
};

use futures_util::StreamExt;
use hound::{SampleFormat, WavReader};
use reqwest::header::{HeaderValue, RANGE};
use serde::Serialize;
use sha2::{Digest, Sha256};
use tauri::{Emitter, Manager};
use tempfile::NamedTempFile;
use tokio::{fs as async_fs, io::AsyncWriteExt};
use whisper_rs::{FullParams, SamplingStrategy, WhisperContext, WhisperContextParameters};

const MODEL_REPOSITORY: &str = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/";
const CHUNK_SAMPLES: usize = 30 * 16_000;

#[derive(Clone, Copy)]
struct Model {
    id: &'static str,
    file_name: &'static str,
    bytes: u64,
    sha256: &'static str,
}

const MODELS: [Model; 4] = [
    Model {
        id: "tiny",
        file_name: "ggml-tiny.bin",
        bytes: 77_691_713,
        sha256: "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21",
    },
    Model {
        id: "base",
        file_name: "ggml-base.bin",
        bytes: 147_951_465,
        sha256: "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe",
    },
    Model {
        id: "medium",
        file_name: "ggml-medium.bin",
        bytes: 1_533_763_059,
        sha256: "6c14d5adee5f86394037b4e4e8b59f1673b6cee10e3cf0b11bbdbee79c156208",
    },
    Model {
        id: "large-v3",
        file_name: "ggml-large-v3.bin",
        bytes: 3_095_033_483,
        sha256: "64d182b440b98d5203c4f9bd541544d84c605196c4f7b845dfa11fb23594d1e2",
    },
];

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ModelStatus {
    id: String,
    downloaded: bool,
    expected_bytes: u64,
    downloaded_bytes: u64,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct Progress {
    percent: u8,
    message: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Segment {
    start_seconds: f64,
    end_seconds: f64,
    text: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct GpuInfo {
    available: bool,
    backend: String,
    device: String,
}

#[derive(Default)]
struct DownloadManager {
    active: Arc<Mutex<HashMap<String, Arc<AtomicBool>>>>,
}

impl DownloadManager {
    fn begin(&self, id: &str) -> Result<DownloadGuard, String> {
        let cancelled = Arc::new(AtomicBool::new(false));
        let mut active = self
            .active
            .lock()
            .map_err(|_| "Could not access model download state.".to_owned())?;
        if active.contains_key(id) {
            return Err("A download for this model is already running.".into());
        }
        active.insert(id.to_owned(), cancelled.clone());
        Ok(DownloadGuard {
            id: id.to_owned(),
            active: self.active.clone(),
            cancelled,
        })
    }

    fn cancel(&self, id: &str) -> Result<bool, String> {
        let active = self
            .active
            .lock()
            .map_err(|_| "Could not access model download state.".to_owned())?;
        if let Some(cancelled) = active.get(id) {
            cancelled.store(true, Ordering::Relaxed);
            Ok(true)
        } else {
            Ok(false)
        }
    }
}

struct DownloadGuard {
    id: String,
    active: Arc<Mutex<HashMap<String, Arc<AtomicBool>>>>,
    cancelled: Arc<AtomicBool>,
}

impl Drop for DownloadGuard {
    fn drop(&mut self) {
        if let Ok(mut active) = self.active.lock() {
            active.remove(&self.id);
        }
    }
}

fn model_by_id(id: &str) -> Result<Model, String> {
    MODELS
        .iter()
        .find(|model| model.id == id)
        .copied()
        .ok_or_else(|| format!("Unknown Whisper model: {id}"))
}

fn model_directory(app: &tauri::AppHandle) -> Result<PathBuf, String> {
    let directory = app
        .path()
        .app_data_dir()
        .map_err(|error| format!("Could not locate application data directory: {error}"))?
        .join("models");
    fs::create_dir_all(&directory)
        .map_err(|error| format!("Could not create model directory: {error}"))?;
    Ok(directory)
}

fn model_path(app: &tauri::AppHandle, model: Model) -> Result<PathBuf, String> {
    Ok(model_directory(app)?.join(model.file_name))
}

fn verification_marker(path: &Path) -> PathBuf {
    path.with_extension("sha256")
}

fn model_is_verified(path: &Path, model: Model) -> Result<bool, String> {
    match path.metadata() {
        Ok(metadata) if metadata.len() == model.bytes => {}
        Ok(_) => return Ok(false),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(false),
        Err(error) => return Err(format!("Could not inspect model file: {error}")),
    }
    let marker = verification_marker(path);
    if matches!(fs::read_to_string(&marker), Ok(value) if value == model.sha256) {
        return Ok(true);
    }
    let valid = sha256_file(path)? == model.sha256;
    if valid {
        fs::write(marker, model.sha256)
            .map_err(|error| format!("Could not record model verification: {error}"))?;
    }
    Ok(valid)
}

#[tauri::command]
fn gpu_info() -> GpuInfo {
    #[cfg(target_os = "macos")]
    {
        GpuInfo {
            available: true,
            backend: "Metal".into(),
            device: "Apple/Metal GPU".into(),
        }
    }

    #[cfg(target_os = "linux")]
    {
        match linux_vulkan_device() {
            Some(device) => GpuInfo {
                available: true,
                backend: "Vulkan".into(),
                device,
            },
            None => GpuInfo {
                available: false,
                backend: "CPU".into(),
                device: "No Vulkan-capable GPU detected".into(),
            },
        }
    }
}

#[cfg(target_os = "linux")]
fn linux_vulkan_device() -> Option<String> {
    use ash::vk;

    let entry = unsafe { ash::Entry::load().ok()? };
    let application = vk::ApplicationInfo::default()
        .application_name(c"diarix")
        .engine_name(c"whisper.cpp")
        .api_version(vk::API_VERSION_1_0);
    let create_info = vk::InstanceCreateInfo::default().application_info(&application);
    let instance = unsafe { entry.create_instance(&create_info, None).ok()? };
    let devices = unsafe { instance.enumerate_physical_devices().ok()? };
    let result = devices.into_iter().find_map(|device| {
        let properties = unsafe { instance.get_physical_device_properties(device) };
        let kind = properties.device_type;
        if kind != vk::PhysicalDeviceType::INTEGRATED_GPU
            && kind != vk::PhysicalDeviceType::DISCRETE_GPU
        {
            return None;
        }
        let name = unsafe { std::ffi::CStr::from_ptr(properties.device_name.as_ptr()) };
        Some(name.to_string_lossy().into_owned())
    });
    unsafe { instance.destroy_instance(None) };
    result
}

#[tauri::command]
fn model_status(app: tauri::AppHandle, model_id: String) -> Result<ModelStatus, String> {
    let model = model_by_id(&model_id)?;
    let path = model_path(&app, model)?;
    let downloaded = model_is_verified(&path, model)?;
    let partial = path.with_extension("bin.part");
    let downloaded_bytes = if downloaded {
        model.bytes
    } else {
        match partial.metadata() {
            Ok(metadata) => metadata.len(),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => 0,
            Err(error) => return Err(format!("Could not inspect partial model: {error}")),
        }
    };
    Ok(ModelStatus {
        id: model.id.into(),
        downloaded,
        expected_bytes: model.bytes,
        downloaded_bytes,
    })
}

#[tauri::command]
async fn download_model(
    app: tauri::AppHandle,
    downloads: tauri::State<'_, DownloadManager>,
    model_id: String,
) -> Result<(), String> {
    let model = model_by_id(&model_id)?;
    let guard = downloads.begin(model.id)?;
    let destination = model_path(&app, model)?;
    if model_is_verified(&destination, model)? {
        return Ok(());
    }
    if destination.exists() {
        fs::remove_file(&destination)
            .map_err(|error| format!("Could not replace invalid model file: {error}"))?;
        let _ = fs::remove_file(verification_marker(&destination));
    }

    let partial = destination.with_extension("bin.part");
    let existing = match partial.metadata() {
        Ok(metadata) => metadata.len(),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => 0,
        Err(error) => return Err(format!("Could not inspect partial download: {error}")),
    };
    let client = reqwest::Client::builder()
        .user_agent("Diarix Desktop")
        .build()
        .map_err(|error| format!("Could not initialize model downloader: {error}"))?;
    let mut request = client.get(format!("{MODEL_REPOSITORY}{}", model.file_name));
    if existing > 0 && existing < model.bytes {
        let range = HeaderValue::from_str(&format!("bytes={existing}-"))
            .map_err(|error| format!("Invalid download range: {error}"))?;
        request = request.header(RANGE, range);
    }
    let response = request
        .send()
        .await
        .map_err(|error| format!("Could not download model: {error}"))?;
    if !response.status().is_success() {
        return Err(format!("Model server returned HTTP {}.", response.status()));
    }

    let append = existing > 0 && response.status() == reqwest::StatusCode::PARTIAL_CONTENT;
    let mut downloaded = if append { existing } else { 0 };
    let mut output = if append {
        async_fs::OpenOptions::new()
            .append(true)
            .open(&partial)
            .await
            .map_err(|error| format!("Could not resume model download: {error}"))?
    } else {
        async_fs::File::create(&partial)
            .await
            .map_err(|error| format!("Could not create model file: {error}"))?
    };
    let mut stream = response.bytes_stream();
    while let Some(chunk) = stream.next().await {
        if guard.cancelled.load(Ordering::Relaxed) {
            return Err("Download canceled. Partial data was kept so it can resume.".into());
        }
        let chunk = chunk.map_err(|error| format!("Model download interrupted: {error}"))?;
        output
            .write_all(&chunk)
            .await
            .map_err(|error| format!("Could not write model file: {error}"))?;
        downloaded = downloaded.saturating_add(chunk.len() as u64);
        let percent = ((downloaded.saturating_mul(100) / model.bytes).min(100)) as u8;
        let _ = app.emit(
            "model-download-progress",
            Progress {
                percent,
                message: format!(
                    "Downloading {} ({percent}%)",
                    model
                        .file_name
                        .trim_start_matches("ggml-")
                        .trim_end_matches(".bin")
                ),
            },
        );
    }
    output
        .flush()
        .await
        .map_err(|error| format!("Could not finish writing model: {error}"))?;
    drop(output);

    let actual_bytes = partial
        .metadata()
        .map_err(|error| format!("Could not inspect downloaded model: {error}"))?
        .len();
    if actual_bytes != model.bytes {
        return Err(format!(
            "Downloaded model size mismatch: expected {} bytes, received {}.",
            model.bytes, actual_bytes
        ));
    }
    let actual_hash = sha256_file(&partial)?;
    if actual_hash != model.sha256 {
        return Err("Downloaded model failed SHA-256 verification.".into());
    }
    fs::rename(&partial, &destination)
        .map_err(|error| format!("Could not install downloaded model: {error}"))?;
    fs::write(verification_marker(&destination), model.sha256)
        .map_err(|error| format!("Could not record model verification: {error}"))?;
    Ok(())
}

#[tauri::command]
fn cancel_model_download(
    downloads: tauri::State<'_, DownloadManager>,
    model_id: String,
) -> Result<bool, String> {
    let model = model_by_id(&model_id)?;
    downloads.cancel(model.id)
}

fn sha256_file(path: &Path) -> Result<String, String> {
    let file = File::open(path).map_err(|error| format!("Could not verify model file: {error}"))?;
    let mut reader = BufReader::new(file);
    let mut digest = Sha256::new();
    let mut buffer = [0_u8; 128 * 1024];
    loop {
        let count = reader
            .read(&mut buffer)
            .map_err(|error| format!("Could not read model for verification: {error}"))?;
        if count == 0 {
            break;
        }
        digest.update(&buffer[..count]);
    }
    Ok(format!("{:x}", digest.finalize()))
}

#[tauri::command]
async fn transcribe_file(
    app: tauri::AppHandle,
    path: String,
    model_id: String,
    language: String,
) -> Result<Vec<Segment>, String> {
    let model = model_by_id(&model_id)?;
    let model_path = model_path(&app, model)?;
    if !model_is_verified(&model_path, model)? {
        return Err("Download and verify the selected model before transcribing.".into());
    }
    let source = PathBuf::from(path);
    if !source.is_file() {
        return Err("The selected media file is no longer available.".into());
    }
    tauri::async_runtime::spawn_blocking(move || {
        transcribe_local(&app, source, model_path, language)
    })
    .await
    .map_err(|error| format!("Transcription worker failed: {error}"))?
}

fn transcribe_local(
    app: &tauri::AppHandle,
    source: PathBuf,
    model: PathBuf,
    language: String,
) -> Result<Vec<Segment>, String> {
    let decoded = NamedTempFile::new()
        .map_err(|error| format!("Could not create temporary audio file: {error}"))?;
    let output = Command::new("ffmpeg")
        .args(["-nostdin", "-v", "error", "-i"])
        .arg(&source)
        .args([
            "-vn",
            "-ac",
            "1",
            "-ar",
            "16000",
            "-c:a",
            "pcm_s16le",
            "-f",
            "wav",
            "-y",
        ])
        .arg(decoded.path())
        .output()
        .map_err(|error| format!("Could not start FFmpeg. Install FFmpeg and retry: {error}"))?;
    if !output.status.success() {
        return Err(format!(
            "Could not decode selected media: {}",
            String::from_utf8_lossy(&output.stderr).trim()
        ));
    }

    let mut reader = WavReader::open(decoded.path())
        .map_err(|error| format!("Could not read decoded audio: {error}"))?;
    let spec = reader.spec();
    if spec.channels != 1
        || spec.sample_rate != 16_000
        || spec.sample_format != SampleFormat::Int
        || spec.bits_per_sample != 16
    {
        return Err("FFmpeg did not produce mono 16 kHz PCM audio.".into());
    }

    let gpu = gpu_info();
    let mut context_parameters = WhisperContextParameters::default();
    context_parameters.use_gpu(gpu.available);
    let context = WhisperContext::new_with_params(
        model
            .to_str()
            .ok_or_else(|| "Model path is not valid UTF-8.".to_owned())?,
        context_parameters,
    )
    .map_err(|error| format!("Could not initialize Whisper with {}: {error}", gpu.backend))?;
    let mut state = context
        .create_state()
        .map_err(|error| format!("Could not create Whisper state: {error}"))?;

    let total_samples = reader.duration() as usize;
    let mut samples = reader.samples::<i16>();
    let mut completed = 0_usize;
    let mut segments = Vec::new();
    loop {
        let mut chunk = Vec::with_capacity(CHUNK_SAMPLES);
        for sample in samples.by_ref().take(CHUNK_SAMPLES) {
            let sample = sample.map_err(|error| format!("Could not read audio sample: {error}"))?;
            chunk.push(sample as f32 / 32768.0);
        }
        if chunk.is_empty() {
            break;
        }

        let mut parameters = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
        parameters.set_n_threads(
            std::thread::available_parallelism().map_or(1, |n| n.get().min(8)) as i32,
        );
        parameters.set_print_progress(false);
        parameters.set_print_realtime(false);
        parameters.set_print_timestamps(false);
        parameters.set_print_special(false);
        parameters.set_no_context(true);
        parameters.set_language(if language == "auto" {
            None
        } else {
            Some(&language)
        });
        state
            .full(parameters, &chunk)
            .map_err(|error| format!("Whisper transcription failed: {error}"))?;

        let offset = completed as f64 / 16_000.0;
        for segment in state.as_iter() {
            let text = segment
                .to_str()
                .map_err(|error| format!("Could not read Whisper segment: {error}"))?
                .trim()
                .to_owned();
            if text.is_empty() {
                continue;
            }
            segments.push(Segment {
                start_seconds: offset + segment.start_timestamp().max(0) as f64 / 100.0,
                end_seconds: offset + segment.end_timestamp().max(0) as f64 / 100.0,
                text,
            });
        }

        completed += chunk.len();
        let percent = if total_samples == 0 {
            100
        } else {
            (completed.saturating_mul(100) / total_samples).min(100) as u8
        };
        let _ = app.emit(
            "transcription-progress",
            Progress {
                percent,
                message: format!("Transcribing audio ({percent}%)"),
            },
        );
    }
    Ok(segments)
}

#[tauri::command]
fn remove_model(app: tauri::AppHandle, model_id: String) -> Result<(), String> {
    let model = model_by_id(&model_id)?;
    let path = model_path(&app, model)?;
    if path.exists() {
        fs::remove_file(&path).map_err(|error| format!("Could not remove model: {error}"))?;
    }
    let marker = verification_marker(&path);
    if marker.exists() {
        fs::remove_file(marker)
            .map_err(|error| format!("Could not remove model metadata: {error}"))?;
    }
    let partial = path.with_extension("bin.part");
    if partial.exists() {
        fs::remove_file(partial)
            .map_err(|error| format!("Could not remove partial model download: {error}"))?;
    }
    Ok(())
}

#[tauri::command]
fn save_transcript(path: String, contents: String) -> Result<(), String> {
    let destination = PathBuf::from(path);
    fs::write(&destination, contents).map_err(|error| format!("Could not save transcript: {error}"))
}

fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .manage(DownloadManager::default())
        .invoke_handler(tauri::generate_handler![
            gpu_info,
            model_status,
            download_model,
            cancel_model_download,
            remove_model,
            transcribe_file,
            save_transcript
        ])
        .run(tauri::generate_context!())
        .expect("error while running Diarix");
}
