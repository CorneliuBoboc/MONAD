use std::{env, process};

use hound::{SampleFormat, WavReader};
use whisper_rs::{FullParams, SamplingStrategy, WhisperContext, WhisperContextParameters};

fn main() {
    if let Err(error) = run() {
        eprintln!("{error}");
        process::exit(1);
    }
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let mut args = env::args().skip(1);
    let model_path = args
        .next()
        .ok_or("Usage: metal_smoke MODEL.bin AUDIO.wav")?;
    let audio_path = args
        .next()
        .ok_or("Usage: metal_smoke MODEL.bin AUDIO.wav")?;

    let mut reader = WavReader::open(audio_path)?;
    let spec = reader.spec();
    if spec.channels != 1
        || spec.sample_rate != 16_000
        || spec.sample_format != SampleFormat::Int
        || spec.bits_per_sample != 16
    {
        return Err("Smoke-test audio must be mono 16 kHz 16-bit PCM.".into());
    }
    let samples = reader
        .samples::<i16>()
        .map(|sample| sample.map(|sample| sample as f32 / 32768.0))
        .collect::<Result<Vec<_>, _>>()?;

    let mut context_parameters = WhisperContextParameters::default();
    context_parameters.use_gpu(true);
    let context = WhisperContext::new_with_params(&model_path, context_parameters)?;
    let mut state = context.create_state()?;
    let mut parameters = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
    parameters.set_language(Some("en"));
    parameters.set_n_threads(2);
    parameters.set_print_progress(false);
    parameters.set_print_realtime(false);
    parameters.set_print_timestamps(false);
    parameters.set_print_special(false);
    state.full(parameters, &samples)?;

    let transcript = state
        .as_iter()
        .map(|segment| segment.to_str().map(str::to_owned))
        .collect::<Result<Vec<_>, _>>()?
        .join("")
        .trim()
        .to_owned();
    if transcript.is_empty() {
        return Err("Whisper completed without producing a transcript.".into());
    }
    println!("Metal inference succeeded: {transcript}");
    Ok(())
}
