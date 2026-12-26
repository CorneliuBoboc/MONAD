package com.monad.diarix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class MainActivity extends Activity {
    private static final int REQUEST_OPEN_MEDIA = 1;
    private static final int REQUEST_SAVE_TRANSCRIPT = 2;
    private static final int REQUEST_SAVE_CLIPS = 3;
    private static final String PREFERENCES = "diarix";
    private static final String MEDIA_URIS = "media_uris";
    private static final String DIARIZATION_ENABLED = "diarization_enabled";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final List<MediaItem> mediaItems = new ArrayList<>();
    private final List<TranscriptSection> transcriptSections = new ArrayList<>();

    private LinearLayout mediaList;
    private Spinner modelSpinner;
    private Spinner languageSpinner;
    private Button selectButton;
    private Button modelButton;
    private Button speakerModelButton;
    private Button cancelDownloadButton;
    private Button transcribeButton;
    private Button saveButton;
    private Button exportClipsButton;
    private ProgressBar progressBar;
    private TextView modelStatus;
    private TextView speakerModelStatus;
    private TextView status;
    private CheckBox speakerDiarizationCheckBox;
    private LinearLayout transcriptList;
    private List<ClipRequest> pendingClipExport = new ArrayList<>();
    private ModelManager.DownloadControl activeDownload;
    private boolean busy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        buildUi();
        loadSavedMedia();
        updateModelStatus();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(22), dp(28), dp(22), dp(24));

        TextView title = new TextView(this);
        title.setText("Diarix");
        title.setTextSize(30);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        page.addView(title);

        TextView intro = new TextView(this);
        intro.setText("Transcribe audio and video locally with sherpa-onnx. "
                + "After downloading a model, transcription works offline; selected media stays on this device.");
        intro.setTextSize(15);
        addSpaced(page, intro, 8);

        TextView mediaHeading = heading("Media files");
        addSpaced(page, mediaHeading, 22);
        selectButton = new Button(this);
        selectButton.setText("Choose audio or video");
        selectButton.setOnClickListener(view -> chooseMedia());
        addSpaced(page, selectButton, 8);

        mediaList = new LinearLayout(this);
        mediaList.setOrientation(LinearLayout.VERTICAL);
        addSpaced(page, mediaList, 4);

        Button clearMedia = new Button(this);
        clearMedia.setText("Remove all selected files");
        clearMedia.setOnClickListener(view -> clearMedia());
        addSpaced(page, clearMedia, 4);

        addSpaced(page, heading("Transcription model"), 22);
        modelSpinner = new Spinner(this);
        ArrayAdapter<String> modelAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item,
                new String[]{
                        ModelManager.Variant.TINY.label,
                        ModelManager.Variant.BASE.label,
                        ModelManager.Variant.MEDIUM.label,
                        ModelManager.Variant.LARGE_V3.label
                });
        modelAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        modelSpinner.setAdapter(modelAdapter);
        page.addView(modelSpinner);

        modelStatus = new TextView(this);
        modelStatus.setTextSize(13);
        addSpaced(page, modelStatus, 4);

        modelButton = new Button(this);
        modelButton.setOnClickListener(view -> downloadOrRemoveModel());
        addSpaced(page, modelButton, 8);

        cancelDownloadButton = new Button(this);
        cancelDownloadButton.setText("Cancel download");
        cancelDownloadButton.setVisibility(View.GONE);
        cancelDownloadButton.setOnClickListener(view -> cancelModelDownload());
        addSpaced(page, cancelDownloadButton, 0);

        addSpaced(page, heading("Language"), 18);
        languageSpinner = new Spinner(this);
        ArrayAdapter<String> languageAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item,
                new String[]{"Auto detect", "Romanian", "English", "German", "French"});
        languageAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        languageSpinner.setAdapter(languageAdapter);
        languageSpinner.setSelection(1);
        page.addView(languageSpinner);

        addSpaced(page, heading("Speaker diarization"), 18);
        speakerModelStatus = new TextView(this);
        speakerModelStatus.setTextSize(13);
        addSpaced(page, speakerModelStatus, 4);

        speakerModelButton = new Button(this);
        speakerModelButton.setOnClickListener(view -> downloadOrRemoveSpeakerModels());
        addSpaced(page, speakerModelButton, 8);

        speakerDiarizationCheckBox = new CheckBox(this);
        speakerDiarizationCheckBox.setText("Label transcript sections by speaker");
        speakerDiarizationCheckBox.setChecked(
                preferences().getBoolean(DIARIZATION_ENABLED, false));
        speakerDiarizationCheckBox.setOnCheckedChangeListener((button, checked) ->
                preferences().edit().putBoolean(DIARIZATION_ENABLED, checked).apply());
        page.addView(speakerDiarizationCheckBox);

        transcribeButton = new Button(this);
        transcribeButton.setText("Transcribe selected files");
        transcribeButton.setOnClickListener(view -> transcribe());
        addSpaced(page, transcribeButton, 18);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setVisibility(View.GONE);
        addSpaced(page, progressBar, 4);

        status = new TextView(this);
        status.setTextSize(14);
        addSpaced(page, status, 8);

        addSpaced(page, heading("Transcript"), 22);
        transcriptList = new LinearLayout(this);
        transcriptList.setOrientation(LinearLayout.VERTICAL);
        addSpaced(page, transcriptList, 8);

        saveButton = new Button(this);
        saveButton.setText("Save transcript as .txt");
        saveButton.setEnabled(false);
        saveButton.setOnClickListener(view -> saveTranscript());
        addSpaced(page, saveButton, 8);

        exportClipsButton = new Button(this);
        exportClipsButton.setText("Export selected sections as WAV clips");
        exportClipsButton.setEnabled(false);
        exportClipsButton.setOnClickListener(view -> exportSelectedClips());
        addSpaced(page, exportClipsButton, 8);

        TextView note = new TextView(this);
        note.setText("Whisper segment timestamps are segment-level, not word-level alignment. "
                + "Speaker labels choose the diarized speaker with the greatest time overlap "
                + "for each transcript section.");
        note.setTextSize(12);
        addSpaced(page, note, 18);

        modelSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(
                    android.widget.AdapterView<?> parent, View view, int position, long id) {
                updateModelStatus();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });

        scroll.addView(page);
        setContentView(scroll);
    }

    private TextView heading(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(17);
        view.setTypeface(null, android.graphics.Typeface.BOLD);
        return view;
    }

    private void chooseMedia() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(intent, REQUEST_OPEN_MEDIA);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) {
            return;
        }
        if (requestCode == REQUEST_OPEN_MEDIA) {
            List<Uri> selected = new ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    selected.add(data.getClipData().getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                selected.add(data.getData());
            }
            int added = 0;
            for (Uri uri : selected) {
                if (findMedia(uri) != null) {
                    continue;
                }
                try {
                    String name = displayName(uri);
                    getContentResolver().takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    mediaItems.add(new MediaItem(uri, name));
                    added++;
                } catch (SecurityException error) {
                    status.setText("Could not retain access to " + uri
                            + ". Choose it again from a document provider that supports persistent access.");
                } catch (RuntimeException error) {
                    status.setText("Could not read the selected media: " + error.getMessage());
                }
            }
            persistMedia();
            renderMedia();
            if (added > 0) {
                status.setText(added + " media file(s) added.");
            }
        } else if (requestCode == REQUEST_SAVE_TRANSCRIPT && data.getData() != null) {
            writeTranscript(data.getData(), buildTranscriptText());
        } else if (requestCode == REQUEST_SAVE_CLIPS && data.getData() != null) {
            writeSelectedClips(data.getData(), new ArrayList<>(pendingClipExport));
        }
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) {
                    String name = cursor.getString(column);
                    if (name != null && !name.isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (RuntimeException error) {
            throw new IllegalStateException("Could not read the selected media name.", error);
        }
        String path = uri.getLastPathSegment();
        return path == null ? "Media file" : path;
    }

    private void renderMedia() {
        mediaList.removeAllViews();
        if (mediaItems.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No media selected.");
            empty.setTextSize(14);
            mediaList.addView(empty);
        }
        for (MediaItem item : mediaItems) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(this);
            name.setText(item.name);
            name.setTextSize(14);
            name.setMaxLines(2);
            row.addView(name, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button remove = new Button(this);
            remove.setText("Remove");
            remove.setOnClickListener(view -> removeMedia(item));
            row.addView(remove);
            addSpaced(mediaList, row, 3);
        }
        updateModelStatus();
    }

    private void removeMedia(MediaItem item) {
        mediaItems.remove(item);
        try {
            getContentResolver().releasePersistableUriPermission(
                    item.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }
        persistMedia();
        renderMedia();
    }

    private void clearMedia() {
        for (MediaItem item : new ArrayList<>(mediaItems)) {
            removeMedia(item);
        }
        status.setText("Selected media cleared.");
    }

    private void persistMedia() {
        Set<String> uris = new HashSet<>();
        for (MediaItem item : mediaItems) {
            uris.add(item.uri.toString());
        }
        preferences().edit().putStringSet(MEDIA_URIS, uris).apply();
    }

    private void loadSavedMedia() {
        Set<String> saved = preferences().getStringSet(MEDIA_URIS, null);
        if (saved == null) {
            renderMedia();
            return;
        }
        for (String value : new HashSet<>(saved)) {
            Uri uri = Uri.parse(value);
            try {
                mediaItems.add(new MediaItem(uri, displayName(uri)));
            } catch (RuntimeException error) {
                status.setText("Some previously selected media is no longer available.");
            }
        }
        renderMedia();
    }

    private SharedPreferences preferences() {
        return getSharedPreferences(PREFERENCES, MODE_PRIVATE);
    }

    private MediaItem findMedia(Uri uri) {
        for (MediaItem item : mediaItems) {
            if (item.uri.equals(uri)) {
                return item;
            }
        }
        return null;
    }

    private ModelManager.Variant selectedVariant() {
        return ModelManager.Variant.values()[modelSpinner.getSelectedItemPosition()];
    }

    private void updateModelStatus() {
        if (modelStatus == null || modelSpinner == null || modelButton == null) {
            return;
        }
        ModelManager.Variant variant = selectedVariant();
        boolean installed = ModelManager.isInstalled(this, variant);
        if (installed) {
            modelStatus.setText("Installed on this device.");
        } else if (variant.hasPartialDownload(this)) {
            modelStatus.setText("Partial download saved. Download again to resume.");
        } else {
            modelStatus.setText("Not installed. Internet is required for the initial model download.");
        }
        modelButton.setText(installed ? "Remove model to free storage" : "Download model");
        modelButton.setEnabled(!busy);
        boolean speakerModelsInstalled = ModelManager.areDiarizationModelsInstalled(this);
        if (speakerModelsInstalled) {
            speakerModelStatus.setText("Speaker models installed on this device.");
        } else if (ModelManager.hasPartialDiarizationDownload(this)) {
            speakerModelStatus.setText("Partial speaker-model download saved. Download again to resume.");
        } else {
            speakerModelStatus.setText("Optional on-device speaker models: about 46 MB.");
        }
        speakerModelButton.setText(speakerModelsInstalled
                ? "Remove speaker models" : "Download speaker models");
        speakerModelButton.setEnabled(!busy);
        speakerDiarizationCheckBox.setEnabled(speakerModelsInstalled && !busy);
        transcribeButton.setEnabled(installed && !mediaItems.isEmpty() && !busy);
    }

    private void downloadOrRemoveModel() {
        ModelManager.Variant variant = selectedVariant();
        if (ModelManager.isInstalled(this, variant)) {
            new AlertDialog.Builder(this)
                    .setTitle("Remove downloaded model?")
                    .setMessage("This frees the model's storage. You can download it again later.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove", (dialog, which) -> {
                        File directory = ModelManager.modelDirectory(this, variant);
                        deleteDirectoryContents(directory);
                        updateModelStatus();
                        status.setText("Model removed.");
                    })
                    .show();
            return;
        }

        confirmModelDownload(variant);
    }

    private void confirmModelDownload(ModelManager.Variant variant) {
        long requiredBytes = variant.pendingDownloadBytes(this);
        long availableBytes = getFilesDir().getUsableSpace();
        long minimumFreeBytes = requiredBytes + ModelManager.STORAGE_RESERVE_BYTES;
        if (availableBytes < minimumFreeBytes) {
            new AlertDialog.Builder(this)
                    .setTitle("Not enough storage")
                    .setMessage("This download needs about "
                            + Formatter.formatShortFileSize(this, minimumFreeBytes)
                            + " free in app storage, including a 100 MB reserve. "
                            + Formatter.formatShortFileSize(this, availableBytes)
                            + " is currently available.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }

        String message = "Download about "
                + Formatter.formatShortFileSize(this, requiredBytes)
                + " to app storage? Available now: "
                + Formatter.formatShortFileSize(this, availableBytes)
                + ". This may use mobile data.";
        if (variant == ModelManager.Variant.LARGE_V3) {
            message += "\n\nLarge-v3 is resource-intensive. Transcription may be slow "
                    + "or fail on devices with limited memory.";
        } else if (variant == ModelManager.Variant.MEDIUM) {
            message += "\n\nMedium may be slow or fail on devices with limited memory.";
        }
        new AlertDialog.Builder(this)
                .setTitle("Download " + variant.label + "?")
                .setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Download", (dialog, which) -> startModelDownload(variant))
                .show();
    }

    private void startModelDownload(ModelManager.Variant variant) {
        long requiredBytes = variant.pendingDownloadBytes(this);
        long minimumFreeBytes = requiredBytes + ModelManager.STORAGE_RESERVE_BYTES;
        if (getFilesDir().getUsableSpace() < minimumFreeBytes) {
            status.setText("Not enough free app storage. Need about "
                    + Formatter.formatShortFileSize(this, minimumFreeBytes)
                    + " including a 100 MB reserve.");
            return;
        }

        ModelManager.DownloadControl downloadControl = new ModelManager.DownloadControl();
        activeDownload = downloadControl;
        setBusy(true);
        cancelDownloadButton.setEnabled(true);
        cancelDownloadButton.setVisibility(View.VISIBLE);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        modelButton.setEnabled(false);
        status.setText("Downloading the " + variant.id + " model...");
        executor.execute(() -> {
            try {
                ModelManager.download(this, variant, (percent, message) -> runOnUiThread(() -> {
                    if (!downloadControl.isCancelled()) {
                        progressBar.setProgress(percent);
                        status.setText(message + " (" + percent + "%)");
                    }
                }), downloadControl);
                runOnUiThread(() -> {
                    status.setText("Model downloaded and verified.");
                    finishWork();
                });
            } catch (ModelManager.DownloadCancelledException error) {
                runOnUiThread(() -> {
                    status.setText("Download canceled. Partial data was kept; download again "
                            + "to resume.");
                    finishWork();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    status.setText("Model download failed: " + error.getMessage());
                    finishWork();
                });
            }
        });
    }

    private void downloadOrRemoveSpeakerModels() {
        if (ModelManager.areDiarizationModelsInstalled(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("Remove speaker models?")
                    .setMessage("This frees storage. You can download them again later.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove", (dialog, which) -> {
                        deleteDirectoryContents(ModelManager.diarizationModelDirectory(this));
                        speakerDiarizationCheckBox.setChecked(false);
                        updateModelStatus();
                        status.setText("Speaker models removed.");
                    })
                    .show();
            return;
        }

        long requiredBytes = ModelManager.pendingDiarizationDownloadBytes(this);
        long availableBytes = getFilesDir().getUsableSpace();
        long minimumFreeBytes = requiredBytes + ModelManager.STORAGE_RESERVE_BYTES;
        if (availableBytes < minimumFreeBytes) {
            new AlertDialog.Builder(this)
                    .setTitle("Not enough storage")
                    .setMessage("The speaker models need about "
                            + Formatter.formatShortFileSize(this, minimumFreeBytes)
                            + " free in app storage, including a 100 MB reserve. "
                            + Formatter.formatShortFileSize(this, availableBytes)
                            + " is currently available.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle("Download speaker models?")
                .setMessage("Download about "
                        + Formatter.formatShortFileSize(this, requiredBytes)
                        + " for local speaker labeling? Available now: "
                        + Formatter.formatShortFileSize(this, availableBytes)
                        + ". This may use mobile data.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Download", (dialog, which) -> startSpeakerModelDownload())
                .show();
    }

    private void startSpeakerModelDownload() {
        long requiredBytes = ModelManager.pendingDiarizationDownloadBytes(this);
        long minimumFreeBytes = requiredBytes + ModelManager.STORAGE_RESERVE_BYTES;
        if (getFilesDir().getUsableSpace() < minimumFreeBytes) {
            status.setText("Not enough free app storage for the speaker models.");
            return;
        }

        ModelManager.DownloadControl downloadControl = new ModelManager.DownloadControl();
        activeDownload = downloadControl;
        setBusy(true);
        cancelDownloadButton.setEnabled(true);
        cancelDownloadButton.setVisibility(View.VISIBLE);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        status.setText("Downloading speaker models...");
        executor.execute(() -> {
            try {
                ModelManager.downloadDiarizationModels(this,
                        (percent, message) -> runOnUiThread(() -> {
                            if (!downloadControl.isCancelled()) {
                                progressBar.setProgress(percent);
                                status.setText(message + " (" + percent + "%)");
                            }
                        }), downloadControl);
                runOnUiThread(() -> {
                    speakerDiarizationCheckBox.setChecked(true);
                    status.setText("Speaker models downloaded and verified.");
                    finishWork();
                });
            } catch (ModelManager.DownloadCancelledException error) {
                runOnUiThread(() -> {
                    status.setText("Speaker-model download canceled. Partial data was kept; "
                            + "download again to resume.");
                    finishWork();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    status.setText("Speaker-model download failed: " + error.getMessage());
                    finishWork();
                });
            }
        });
    }

    private void cancelModelDownload() {
        if (activeDownload != null) {
            cancelDownloadButton.setEnabled(false);
            status.setText("Canceling download...");
            activeDownload.cancel();
        }
    }

    private void transcribe() {
        if (mediaItems.isEmpty()) {
            status.setText("Choose at least one audio or video file.");
            return;
        }
        ModelManager.Variant variant = selectedVariant();
        if (!ModelManager.isInstalled(this, variant)) {
            status.setText("Download the selected model first.");
            return;
        }
        boolean labelSpeakers = speakerDiarizationCheckBox.isChecked();
        if (labelSpeakers && !ModelManager.areDiarizationModelsInstalled(this)) {
            status.setText("Download the speaker models before enabling speaker labels.");
            return;
        }
        List<MediaItem> sources = new ArrayList<>(mediaItems);
        String language = selectedLanguage();
        setBusy(true);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        transcriptSections.clear();
        renderTranscriptSections();

        executor.execute(() -> {
            try {
                List<TranscriptSection> completedSections = new ArrayList<>();
                for (int index = 0; index < sources.size(); index++) {
                    MediaItem item = sources.get(index);
                    int sourceIndex = index;
                    runOnUiThread(() -> status.setText(
                            "Decoding " + (sourceIndex + 1) + "/" + sources.size() + ": " + item.name));
                    File pcmFile = new File(getCacheDir(), "diarix-" + UUID.randomUUID() + ".pcm");
                    try {
                        MediaAudioDecoder.decodeToPcm16(this, item.uri, pcmFile, percent ->
                                runOnUiThread(() -> {
                                    int overall = (sourceIndex * 100) / sources.size()
                                            + percent / sources.size();
                                    progressBar.setProgress(overall);
                                }));
                        List<SherpaTranscriber.Segment> segments = SherpaTranscriber.transcribe(
                                pcmFile,
                                ModelManager.modelDirectory(this, variant),
                                variant,
                                language,
                                (percent, message) -> runOnUiThread(() -> {
                                    status.setText(message + ": " + item.name);
                                    int overall = (sourceIndex * 100) / sources.size()
                                            + percent / sources.size();
                                    progressBar.setProgress(overall);
                                }));
                        List<SherpaDiarizer.SpeakerTurn> speakerTurns = new ArrayList<>();
                        if (labelSpeakers) {
                            runOnUiThread(() -> status.setText(
                                    "Diarizing speakers: " + item.name));
                            speakerTurns = SherpaDiarizer.diarize(
                                    pcmFile,
                                    ModelManager.diarizationModelDirectory(this),
                                    percent -> runOnUiThread(() -> {
                                        status.setText("Diarizing speakers: " + item.name);
                                        int overall = (sourceIndex * 100) / sources.size()
                                                + 50 / sources.size()
                                                + percent / (2 * sources.size());
                                        progressBar.setProgress(overall);
                                    }));
                        }
                        for (SherpaTranscriber.Segment segment : segments) {
                            completedSections.add(new TranscriptSection(
                                    item, segment.startMillis, segment.endMillis, segment.text,
                                    labelSpeakers ? SherpaDiarizer.speakerFor(
                                            segment.startMillis, segment.endMillis, speakerTurns) : -1));
                        }
                    } finally {
                        if (pcmFile.exists() && !pcmFile.delete()) {
                            throw new IllegalStateException(
                                    "Could not remove temporary decoded audio: " + pcmFile.getName());
                        }
                    }
                }
                runOnUiThread(() -> {
                    transcriptSections.clear();
                    transcriptSections.addAll(completedSections);
                    renderTranscriptSections();
                    updateTranscriptActions();
                    status.setText("Transcription complete.");
                    finishWork();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    status.setText("Transcription failed: " + error.getMessage());
                    finishWork();
                });
            }
        });
    }

    private String selectedLanguage() {
        switch (languageSpinner.getSelectedItemPosition()) {
            case 1: return "ro";
            case 2: return "en";
            case 3: return "de";
            case 4: return "fr";
            default: return "auto";
        }
    }

    private void saveTranscript() {
        if (transcriptSections.isEmpty()) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, "diarix-transcript.txt");
        startActivityForResult(intent, REQUEST_SAVE_TRANSCRIPT);
    }

    private void writeTranscript(Uri destination, String text) {
        try (OutputStream output = getContentResolver().openOutputStream(destination, "w")) {
            if (output == null) {
                throw new IllegalStateException("Could not open the selected destination.");
            }
            output.write(text.getBytes(StandardCharsets.UTF_8));
            status.setText("Transcript saved.");
        } catch (Exception error) {
            status.setText("Could not save transcript: " + error.getMessage());
        }
    }

    private void renderTranscriptSections() {
        transcriptList.removeAllViews();
        if (transcriptSections.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Your transcript will appear here.");
            empty.setTextSize(15);
            empty.setPadding(dp(12), dp(12), dp(12), dp(12));
            empty.setBackgroundColor(0xfff1f1f1);
            transcriptList.addView(empty);
            updateTranscriptActions();
            return;
        }

        for (TranscriptSection section : transcriptSections) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(10), dp(8), dp(10), dp(10));
            row.setBackgroundColor(0xfff1f1f1);

            section.selected = new CheckBox(this);
            String speaker = section.speakerId < 0
                    ? "" : speakerLabel(section.speakerId) + "  ";
            section.selected.setText(section.source.name + "  " + speaker + "["
                    + formatTime(section.startMillis) + " - "
                    + formatTime(section.endMillis) + "]");
            section.selected.setChecked(true);
            row.addView(section.selected);

            section.editor = new EditText(this);
            section.editor.setText(section.text);
            section.editor.setTextSize(15);
            section.editor.setGravity(Gravity.TOP);
            section.editor.setMinLines(2);
            section.editor.setHint("Edit this transcript section");
            row.addView(section.editor, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            addSpaced(transcriptList, row, 6);
        }
        updateTranscriptActions();
    }

    private void updateTranscriptActions() {
        boolean hasTranscript = !transcriptSections.isEmpty();
        if (saveButton != null) {
            saveButton.setEnabled(hasTranscript);
        }
        if (exportClipsButton != null) {
            exportClipsButton.setEnabled(hasTranscript);
        }
    }

    private String buildTranscriptText() {
        StringBuilder text = new StringBuilder();
        MediaItem currentSource = null;
        for (TranscriptSection section : transcriptSections) {
            if (currentSource != section.source) {
                if (text.length() > 0) {
                    text.append('\n');
                }
                text.append("=== ").append(section.source.name).append(" ===\n");
                currentSource = section.source;
            }
            text.append('[')
                    .append(formatTime(section.startMillis))
                    .append(" - ")
                    .append(formatTime(section.endMillis)).append("] ");
            if (section.speakerId >= 0) {
                text.append(speakerLabel(section.speakerId)).append(": ");
            }
            text.append(section.editor.getText().toString().trim()).append('\n');
        }
        return text.toString().trim();
    }

    private String speakerLabel(int speakerId) {
        return "Speaker " + (speakerId + 1);
    }

    private void exportSelectedClips() {
        pendingClipExport.clear();
        for (int i = 0; i < transcriptSections.size(); i++) {
            TranscriptSection section = transcriptSections.get(i);
            if (section.selected.isChecked()) {
                pendingClipExport.add(new ClipRequest(
                        i + 1, section.source, section.startMillis, section.endMillis));
            }
        }
        if (pendingClipExport.isEmpty()) {
            status.setText("Select at least one transcript section to export.");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, "diarix-clips.zip");
        startActivityForResult(intent, REQUEST_SAVE_CLIPS);
    }

    private void writeSelectedClips(Uri destination, List<ClipRequest> clips) {
        if (clips.isEmpty()) {
            return;
        }
        setBusy(true);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        executor.execute(() -> {
            List<File> temporaryPcmFiles = new ArrayList<>();
            try {
                OutputStream output = getContentResolver().openOutputStream(destination, "w");
                if (output == null) {
                    throw new IOException("Could not open the selected destination.");
                }
                try (ZipOutputStream zip = new ZipOutputStream(output)) {
                    Map<Uri, List<ClipRequest>> clipsBySource = new LinkedHashMap<>();
                    for (ClipRequest clip : clips) {
                        clipsBySource.computeIfAbsent(
                                clip.source.uri, unused -> new ArrayList<>()).add(clip);
                    }

                    int sourceIndex = 0;
                    for (List<ClipRequest> sourceClips : clipsBySource.values()) {
                        MediaItem source = sourceClips.get(0).source;
                        File pcmFile = new File(
                                getCacheDir(), "diarix-clips-" + UUID.randomUUID() + ".pcm");
                        temporaryPcmFiles.add(pcmFile);
                        int currentSource = ++sourceIndex;
                        runOnUiThread(() -> status.setText(
                                "Decoding audio for clips: " + source.name));
                        MediaAudioDecoder.decodeToPcm16(this, source.uri, pcmFile, percent ->
                                runOnUiThread(() -> progressBar.setProgress(
                                        (currentSource - 1) * 100 / clipsBySource.size()
                                                + percent / clipsBySource.size())));

                        try (RandomAccessFile pcm = new RandomAccessFile(pcmFile, "r")) {
                            long totalSamples = pcm.length() / 2;
                            for (ClipRequest clip : sourceClips) {
                                writeClipEntry(zip, pcm, totalSamples, clip);
                            }
                        }
                    }
                    zip.finish();
                }
                runOnUiThread(() -> {
                    status.setText("Selected audio clips saved as a ZIP archive.");
                    finishWork();
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    status.setText("Could not export audio clips: " + error.getMessage());
                    finishWork();
                });
            } finally {
                for (File file : temporaryPcmFiles) {
                    if (file.exists() && !file.delete()) {
                        android.util.Log.w("Diarix", "Could not remove temporary audio: "
                                + file.getName());
                    }
                }
            }
        });
    }

    private void writeClipEntry(
            ZipOutputStream zip,
            RandomAccessFile pcm,
            long totalSamples,
            ClipRequest clip) throws IOException {
        long startSample = Math.min(totalSamples,
                clip.startMillis * SherpaTranscriber.SAMPLE_RATE / 1000);
        long endSample = Math.min(totalSamples,
                clip.endMillis * SherpaTranscriber.SAMPLE_RATE / 1000);
        if (endSample <= startSample) {
            throw new IOException("A selected section has no audio samples: "
                    + clip.source.name);
        }
        long dataBytes = (endSample - startSample) * 2;
        if (dataBytes > 0xffff_ffffL - 36) {
            throw new IOException("A selected clip is too large for a WAV file.");
        }

        String baseName = clip.source.name.replaceAll("\\.[^.]*$", "")
                .replaceAll("[^A-Za-z0-9._-]", "_");
        if (baseName.isEmpty()) {
            baseName = "audio";
        }
        if (baseName.length() > 80) {
            baseName = baseName.substring(0, 80);
        }
        String timestamp = formatTime(clip.startMillis)
                .replace(':', '-').replace('.', '_');
        zip.putNextEntry(new ZipEntry(String.format(
                Locale.ROOT, "%s-section-%03d-%s.wav", baseName, clip.index, timestamp)));
        writeWavHeader(zip, dataBytes);

        pcm.seek(startSample * 2);
        byte[] buffer = new byte[32 * 1024];
        long remaining = dataBytes;
        while (remaining > 0) {
            int count = pcm.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count < 0) {
                throw new IOException("Decoded audio ended before the selected clip.");
            }
            zip.write(buffer, 0, count);
            remaining -= count;
        }
        zip.closeEntry();
    }

    private void writeWavHeader(OutputStream output, long dataBytes) throws IOException {
        output.write(new byte[]{'R', 'I', 'F', 'F'});
        writeLittleEndianInt(output, (int) (36 + dataBytes));
        output.write(new byte[]{'W', 'A', 'V', 'E', 'f', 'm', 't', ' '});
        writeLittleEndianInt(output, 16);
        writeLittleEndianShort(output, 1);
        writeLittleEndianShort(output, 1);
        writeLittleEndianInt(output, SherpaTranscriber.SAMPLE_RATE);
        writeLittleEndianInt(output, SherpaTranscriber.SAMPLE_RATE * 2);
        writeLittleEndianShort(output, 2);
        writeLittleEndianShort(output, 16);
        output.write(new byte[]{'d', 'a', 't', 'a'});
        writeLittleEndianInt(output, (int) dataBytes);
    }

    private void writeLittleEndianInt(OutputStream output, int value) throws IOException {
        output.write(value & 0xff);
        output.write((value >>> 8) & 0xff);
        output.write((value >>> 16) & 0xff);
        output.write((value >>> 24) & 0xff);
    }

    private void writeLittleEndianShort(OutputStream output, int value) throws IOException {
        output.write(value & 0xff);
        output.write((value >>> 8) & 0xff);
    }

    private void setBusy(boolean busy) {
        this.busy = busy;
        selectButton.setEnabled(!busy);
        modelButton.setEnabled(!busy);
        speakerModelButton.setEnabled(!busy);
        modelSpinner.setEnabled(!busy);
        languageSpinner.setEnabled(!busy);
        speakerDiarizationCheckBox.setEnabled(
                !busy && ModelManager.areDiarizationModelsInstalled(this));
        transcribeButton.setEnabled(!busy);
        saveButton.setEnabled(!busy && !transcriptSections.isEmpty());
        exportClipsButton.setEnabled(!busy && !transcriptSections.isEmpty());
    }

    private void finishWork() {
        activeDownload = null;
        cancelDownloadButton.setEnabled(true);
        cancelDownloadButton.setVisibility(View.GONE);
        setBusy(false);
        modelButton.setEnabled(true);
        progressBar.setVisibility(View.GONE);
        updateModelStatus();
    }

    private void deleteDirectoryContents(File directory) {
        File[] children = directory.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    deleteDirectoryContents(child);
                } else if (!child.delete()) {
                    status.setText("Could not delete model file: " + child.getName());
                    return;
                }
            }
        }
        if (directory.exists() && !directory.delete()) {
            status.setText("Could not remove model directory.");
        }
    }

    private String formatTime(long totalMillis) {
        long totalSeconds = totalMillis / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        long millis = totalMillis % 1000;
        return String.format(
                java.util.Locale.ROOT, "%02d:%02d:%02d.%03d", hours, minutes, seconds, millis);
    }

    private void addSpaced(LinearLayout parent, View child, int topDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topDp);
        parent.addView(child, params);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    @Override
    protected void onDestroy() {
        executor.shutdown();
        super.onDestroy();
    }

    private static final class MediaItem {
        final Uri uri;
        final String name;

        MediaItem(Uri uri, String name) {
            this.uri = uri;
            this.name = name;
        }
    }

    private static final class TranscriptSection {
        final MediaItem source;
        final long startMillis;
        final long endMillis;
        final String text;
        final int speakerId;
        CheckBox selected;
        EditText editor;

        TranscriptSection(
                MediaItem source, long startMillis, long endMillis, String text, int speakerId) {
            this.source = source;
            this.startMillis = startMillis;
            this.endMillis = endMillis;
            this.text = text;
            this.speakerId = speakerId;
        }
    }

    private static final class ClipRequest {
        final int index;
        final MediaItem source;
        final long startMillis;
        final long endMillis;

        ClipRequest(int index, MediaItem source, long startMillis, long endMillis) {
            this.index = index;
            this.source = source;
            this.startMillis = startMillis;
            this.endMillis = endMillis;
        }
    }
}
