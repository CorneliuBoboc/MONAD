import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { confirm, open, save } from "@tauri-apps/plugin-dialog";
import "./style.css";

const models = [
  { id: "tiny", label: "Tiny · 74 MiB" },
  { id: "base", label: "Base · 141 MiB" },
  { id: "medium", label: "Medium · 1.43 GiB" },
  { id: "large-v3", label: "Large-v3 · 2.88 GiB" },
];

const app = document.querySelector("#app");
const state = {
  files: [],
  sections: [],
  selectedModel: "tiny",
  busy: false,
};

app.innerHTML = `
  <main class="shell">
    <header class="topbar">
      <div class="brand-mark">D</div>
      <div>
        <h1>Diarix</h1>
        <p>Private, on-device transcription</p>
      </div>
      <div class="gpu-pill" id="gpu-status">Checking GPU…</div>
    </header>
    <section class="workspace">
      <aside class="sidebar">
        <div class="section-title"><span>01</span> Media</div>
        <button class="primary-button" id="choose-files">Choose audio or video</button>
        <div class="file-list" id="file-list"></div>
        <div class="section-title model-title"><span>02</span> Transcription</div>
        <label class="field-label" for="model">Whisper model</label>
        <select id="model">${models.map((model) =>
          `<option value="${model.id}">${model.label}</option>`,
        ).join("")}</select>
        <label class="field-label" for="language">Language</label>
        <select id="language">
          <option value="auto">Auto detect</option>
          <option value="ro">Romanian</option>
          <option value="en">English</option>
          <option value="de">German</option>
          <option value="fr">French</option>
        </select>
        <button class="secondary-button" id="model-action">Check model…</button>
        <button class="cancel-button" id="cancel-download" hidden>Cancel download</button>
        <button class="primary-button transcribe-button" id="transcribe" disabled>Transcribe files</button>
        <div class="progress-track"><div id="progress-value"></div></div>
        <p class="status" id="status">Choose media to begin.</p>
        <p class="privacy-note">Audio and transcripts stay on this device.</p>
      </aside>
      <section class="transcript-pane">
        <div class="transcript-header">
          <div>
            <div class="section-title"><span>03</span> Transcript</div>
            <p class="transcript-hint">Review and edit timed sections before export.</p>
          </div>
          <button class="secondary-button" id="save-transcript" disabled>Export .txt</button>
        </div>
        <div id="transcript" class="transcript-list">
          <div class="empty-state">
            <div class="waveform">▂ ▅ ▃ ▇ ▄ ▆ ▂</div>
            <h2>Your transcript will appear here</h2>
            <p>Choose an audio or video file, then start a local transcription.</p>
          </div>
        </div>
      </section>
    </section>
    <footer><span>DIARIX DESKTOP</span><span>Whisper runs locally · no account required</span></footer>
  </main>
`;

const byId = (id) => document.getElementById(id);
const status = (message) => { byId("status").textContent = message; };
const formatTime = (seconds) => {
  const total = Math.max(0, Math.floor(seconds));
  return `${String(Math.floor(total / 3600)).padStart(2, "0")}:${String(Math.floor((total % 3600) / 60)).padStart(2, "0")}:${String(total % 60).padStart(2, "0")}`;
};

await listen("model-download-progress", ({ payload }) => {
  byId("progress-value").style.width = `${payload.percent}%`;
  status(payload.message);
});
await listen("transcription-progress", ({ payload }) => {
  byId("progress-value").style.width = `${payload.percent}%`;
  status(payload.message);
});

try {
  const gpu = await invoke("gpu_info");
  byId("gpu-status").textContent = gpu.available
    ? `${gpu.backend} · ${gpu.device}`
    : "CPU mode · no supported GPU";
  byId("gpu-status").classList.toggle("gpu-ready", gpu.available);
} catch (error) {
  byId("gpu-status").textContent = "GPU status unavailable";
  status(String(error));
}

async function updateModelStatus() {
  const modelId = byId("model").value;
  state.selectedModel = modelId;
  try {
    const model = await invoke("model_status", { modelId });
    const action = byId("model-action");
    action.textContent = model.downloaded
      ? "Model ready · remove download"
      : model.downloadedBytes > 0
        ? "Resume model download"
        : "Download model";
    action.dataset.installed = String(model.downloaded);
    action.disabled = state.busy;
  } catch (error) {
    status(String(error));
  }
  byId("transcribe").disabled = state.busy || state.files.length === 0;
}

function renderFiles() {
  const list = byId("file-list");
  list.innerHTML = state.files.map((file, index) => `
    <div class="file-row">
      <span class="file-icon">♫</span>
      <span class="file-name" title="${escapeHtml(file.name)}">${escapeHtml(file.name)}</span>
      <button class="remove-file" data-index="${index}" aria-label="Remove ${escapeHtml(file.name)}" ${state.busy ? "disabled" : ""}>×</button>
    </div>
  `).join("");
  list.querySelectorAll(".remove-file").forEach((button) => {
    button.addEventListener("click", () => {
      state.files.splice(Number(button.dataset.index), 1);
      renderFiles();
    });
  });
  byId("transcribe").disabled = state.busy || state.files.length === 0;
}

function escapeHtml(value) {
  return value.replace(/[&<>"']/g, (char) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[char]);
}

function renderTranscript() {
  const container = byId("transcript");
  const saveButton = byId("save-transcript");
  saveButton.disabled = state.busy || state.sections.length === 0;
  if (state.sections.length === 0) {
    container.innerHTML = `
      <div class="empty-state">
        <div class="waveform">▂ ▅ ▃ ▇ ▄ ▆ ▂</div>
        <h2>Your transcript will appear here</h2>
        <p>Choose an audio or video file, then start a local transcription.</p>
      </div>`;
    return;
  }

  container.innerHTML = state.sections.map((section, index) => `
    <article class="transcript-section">
      <label class="segment-meta">
        <input type="checkbox" class="include-segment" data-index="${index}" ${section.included ? "checked" : ""}>
        <span>${escapeHtml(section.fileName)}</span>
        <time>${formatTime(section.startSeconds)} – ${formatTime(section.endSeconds)}</time>
      </label>
      <textarea class="segment-text" data-index="${index}" rows="2">${escapeHtml(section.text)}</textarea>
    </article>
  `).join("");
  container.querySelectorAll(".include-segment").forEach((input) => {
    input.addEventListener("change", () => {
      state.sections[Number(input.dataset.index)].included = input.checked;
    });
  });
  container.querySelectorAll(".segment-text").forEach((textarea) => {
    textarea.addEventListener("input", () => {
      state.sections[Number(textarea.dataset.index)].text = textarea.value;
    });
  });
}

byId("choose-files").addEventListener("click", async () => {
  const selected = await open({
    multiple: true,
    filters: [{ name: "Audio and video", extensions: [
      "wav", "mp3", "m4a", "aac", "flac", "ogg", "opus",
      "mp4", "mov", "mkv", "webm", "avi", "m4v",
    ] }],
  });
  if (!selected) return;
  const paths = Array.isArray(selected) ? selected : [selected];
  for (const path of paths) {
    if (!state.files.some((file) => file.path === path)) {
      state.files.push({ path, name: path.split(/[\\/]/).pop() || path });
    }
  }
  renderFiles();
  status(`${state.files.length} file${state.files.length === 1 ? "" : "s"} ready.`);
});

byId("model").addEventListener("change", updateModelStatus);
byId("model-action").addEventListener("click", async () => {
  if (byId("model-action").dataset.installed === "true") {
    setBusy(true);
    try {
      await invoke("remove_model", { modelId: state.selectedModel });
      status("Downloaded model removed.");
    } catch (error) {
      status(String(error));
    } finally {
      setBusy(false);
      await updateModelStatus();
    }
    return;
  }
  if (state.selectedModel === "medium" || state.selectedModel === "large-v3") {
    const accepted = await confirm(
      `${state.selectedModel === "medium" ? "Medium (~1.43 GiB)" : "Large-v3 (~2.88 GiB)"} requires a large download. Continue?`,
      { title: "Download large Whisper model", kind: "warning" },
    );
    if (!accepted) return;
  }
  setBusy(true);
  byId("cancel-download").hidden = false;
  try {
    await invoke("download_model", { modelId: state.selectedModel });
    status("Model downloaded and verified.");
    byId("progress-value").style.width = "100%";
  } catch (error) {
    status(String(error));
  } finally {
    byId("cancel-download").hidden = true;
    setBusy(false);
    await updateModelStatus();
  }
});

byId("cancel-download").addEventListener("click", async () => {
  try {
    await invoke("cancel_model_download", { modelId: state.selectedModel });
  } catch (error) {
    status(String(error));
  }
});

byId("transcribe").addEventListener("click", async () => {
  if (state.files.length === 0) return;
  setBusy(true);
  state.sections = [];
  renderTranscript();
  try {
    for (const file of state.files) {
      status(`Transcribing ${file.name}…`);
      const segments = await invoke("transcribe_file", {
        path: file.path,
        modelId: state.selectedModel,
        language: byId("language").value,
      });
      state.sections.push(...segments.map((segment) => ({
        ...segment, fileName: file.name, included: true,
      })));
      renderTranscript();
    }
    status(`Transcription complete · ${state.sections.length} timed sections.`);
  } catch (error) {
    status(String(error));
  } finally {
    setBusy(false);
    renderTranscript();
    await updateModelStatus();
  }
});

byId("save-transcript").addEventListener("click", async () => {
  const destination = await save({
    defaultPath: "transcript.txt",
    filters: [{ name: "Text file", extensions: ["txt"] }],
  });
  if (!destination) return;
  const lines = [];
  let currentFile = "";
  for (const section of state.sections) {
    if (!section.included) continue;
    if (section.fileName !== currentFile) {
      if (lines.length > 0) lines.push("");
      currentFile = section.fileName;
      lines.push(`=== ${currentFile} ===`);
    }
    lines.push(`[${formatTime(section.startSeconds)} - ${formatTime(section.endSeconds)}] ${section.text.trim()}`);
  }
  try {
    await invoke("save_transcript", { path: destination, contents: lines.join("\n") });
    status("Transcript exported.");
  } catch (error) {
    status(String(error));
  }
});

function setBusy(busy) {
  state.busy = busy;
  byId("choose-files").disabled = busy;
  byId("model").disabled = busy;
  byId("language").disabled = busy;
  byId("transcribe").disabled = busy || state.files.length === 0;
  byId("save-transcript").disabled = busy || state.sections.length === 0;
  byId("model-action").disabled = busy;
  document.querySelectorAll(".remove-file").forEach((button) => { button.disabled = busy; });
  if (!busy) byId("progress-value").style.width = "0%";
}

renderFiles();
renderTranscript();
await updateModelStatus();
