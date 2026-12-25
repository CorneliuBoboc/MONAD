package com.monad.morphix;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int REQUEST_OPEN = 1;
    private static final int REQUEST_SAVE = 2;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Uri sourceUri;
    private String sourceName;
    private Spinner actionSpinner;
    private Spinner targetSpinner;
    private Spinner aiProviderSpinner;
    private Spinner tocDepthSpinner;
    private LinearLayout aiOptions;
    private TextView tocDepthLabel;
    private EditText apiKeyInput;
    private EditText modelInput;
    private CheckBox aiDisclosureCheck;
    private TextView targetLabel;
    private EditText rangesInput;
    private TextView rangesHint;
    private Button actionButton;
    private TextView sourceLabel;
    private TextView statusLabel;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        PDFBoxResourceLoader.init(getApplicationContext());

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(24), dp(28), dp(24), dp(24));
        page.setGravity(Gravity.TOP);

        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);

        TextView title = new TextView(this);
        title.setText("Morphix");
        title.setTextSize(30);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        page.addView(title);

        TextView description = new TextView(this);
        description.setText("Convert or split documents locally on your device. DRM-protected books cannot be converted.");
        description.setTextSize(16);
        addSpaced(page, description, 8);

        Button chooseButton = new Button(this);
        chooseButton.setText("Choose document");
        chooseButton.setOnClickListener(view -> chooseSource());
        addSpaced(page, chooseButton, 20);

        sourceLabel = new TextView(this);
        sourceLabel.setText("No document selected");
        sourceLabel.setTextSize(14);
        addSpaced(page, sourceLabel, 16);

        TextView actionLabel = new TextView(this);
        actionLabel.setText("Action");
        actionLabel.setTextSize(16);
        actionLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        addSpaced(page, actionLabel, 16);

        actionSpinner = new Spinner(this);
        ArrayAdapter<String> actions = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item,
                new String[]{"Convert", "Split into parts", "Smart split (AI)", "Generate TOC (AI)"});
        actions.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        actionSpinner.setAdapter(actions);
        page.addView(actionSpinner);

        targetLabel = new TextView(this);
        targetLabel.setText("Convert to");
        targetLabel.setTextSize(16);
        targetLabel.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        addSpaced(page, targetLabel, 16);

        rangesInput = new EditText(this);
        rangesInput.setSingleLine(true);
        rangesInput.setInputType(InputType.TYPE_CLASS_TEXT);
        rangesInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        rangesInput.setHint("For example: 1-3,5");
        addSpaced(page, rangesInput, 8);

        rangesHint = new TextView(this);
        rangesHint.setTextSize(13);
        addSpaced(page, rangesHint, 4);

        targetSpinner = new Spinner(this);
        ArrayAdapter<String> formats = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item,
                new String[]{"EPUB", "HTML", "Markdown", "Plain text", "DOCX", "PDF"});
        formats.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        targetSpinner.setAdapter(formats);
        page.addView(targetSpinner);

        aiOptions = new LinearLayout(this);
        aiOptions.setOrientation(LinearLayout.VERTICAL);
        addSpaced(page, aiOptions, 18);

        TextView aiNotice = new TextView(this);
        aiNotice.setText("AI features send extracted document text or a page/chapter outline to the provider you choose. Your API key is used for this request only and is not saved.");
        aiNotice.setTextSize(13);
        addSpaced(aiOptions, aiNotice, 0);

        TextView providerLabel = new TextView(this);
        providerLabel.setText("AI provider");
        providerLabel.setTextSize(14);
        addSpaced(aiOptions, providerLabel, 8);

        aiProviderSpinner = new Spinner(this);
        ArrayAdapter<String> providers = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item,
                new String[]{"Gemini (Google)", "Claude (Anthropic)"});
        providers.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        aiProviderSpinner.setAdapter(providers);
        aiOptions.addView(aiProviderSpinner);

        TextView keyLabel = new TextView(this);
        keyLabel.setText("API key (required for AI)");
        keyLabel.setTextSize(14);
        addSpaced(aiOptions, keyLabel, 8);

        apiKeyInput = new EditText(this);
        apiKeyInput.setSingleLine(true);
        apiKeyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKeyInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        apiKeyInput.setHint("Paste provider API key");
        apiKeyInput.setSaveEnabled(false);
        apiKeyInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        addSpaced(aiOptions, apiKeyInput, 4);

        TextView modelLabel = new TextView(this);
        modelLabel.setText("Model override (optional)");
        modelLabel.setTextSize(14);
        addSpaced(aiOptions, modelLabel, 8);

        modelInput = new EditText(this);
        modelInput.setSingleLine(true);
        modelInput.setInputType(InputType.TYPE_CLASS_TEXT);
        modelInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        modelInput.setHint("Use provider default");
        addSpaced(aiOptions, modelInput, 4);

        aiDisclosureCheck = new CheckBox(this);
        aiDisclosureCheck.setText("I understand document text will be sent to this AI provider.");
        addSpaced(aiOptions, aiDisclosureCheck, 8);

        tocDepthLabel = new TextView(this);
        tocDepthLabel.setText("TOC detail");
        tocDepthLabel.setTextSize(14);
        addSpaced(aiOptions, tocDepthLabel, 8);

        tocDepthSpinner = new Spinner(this);
        ArrayAdapter<String> depths = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item,
                new String[]{"Detailed", "Extremely detailed", "Concise"});
        depths.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        tocDepthSpinner.setAdapter(depths);
        aiOptions.addView(tocDepthSpinner);

        actionButton = new Button(this);
        actionButton.setText("Convert and save");
        actionButton.setOnClickListener(view -> chooseDestination());
        addSpaced(page, actionButton, 20);

        statusLabel = new TextView(this);
        statusLabel.setTextSize(14);
        addSpaced(page, statusLabel, 8);

        TextView supported = new TextView(this);
        supported.setText("Input: PDF, DOCX, MOBI/PRC, EPUB, TXT, Markdown and HTML. Output: PDF, DOCX, EPUB, HTML, Markdown and TXT. Scanned PDF pages are OCR'd locally. AI tools require internet and a provider key.");
        supported.setTextSize(13);
        addSpaced(page, supported, 24);

        actionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateActionControls();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        updateActionControls();
        scrollView.addView(page);
        setContentView(scrollView);
    }

    private void chooseSource() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_OPEN);
    }

    private void chooseDestination() {
        if (sourceUri == null) {
            statusLabel.setText("Choose a document first.");
            return;
        }

        int action = actionSpinner.getSelectedItemPosition();
        boolean splitting = action == 1;
        boolean aiOperation = action == 2 || action == 3;
        if (splitting && !DocumentConverter.supportsSplitting(sourceName)) {
            statusLabel.setText("Splitting is supported for PDF, EPUB, DOCX, TXT, Markdown and HTML.");
            return;
        }
        if (splitting && rangesInput.getText().toString().trim().isEmpty()) {
            statusLabel.setText("Enter page, chapter, or section ranges first.");
            return;
        }
        if (aiOperation && apiKeyInput.getText().toString().trim().isEmpty()) {
            statusLabel.setText("Enter an API key to use AI features.");
            return;
        }
        if (aiOperation && !aiDisclosureCheck.isChecked()) {
            statusLabel.setText("Confirm that document text may be sent to the selected AI provider.");
            return;
        }
        String format = splitting || action == 2 ? "zip" : action == 3 ? "md" : selectedFormat();
        String filename = action == 3
                ? DocumentConverter.tocOutputName(sourceName)
                : DocumentConverter.outputName(sourceName, format);
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(DocumentConverter.mimeType(format));
        intent.putExtra(Intent.EXTRA_TITLE, filename);
        startActivityForResult(intent, REQUEST_SAVE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;

        if (requestCode == REQUEST_OPEN) {
            sourceUri = data.getData();
            sourceName = displayName(sourceUri);
            sourceLabel.setText(sourceName);
            statusLabel.setText("");
            updateActionControls();
        } else if (requestCode == REQUEST_SAVE) {
            Uri destination = data.getData();
            int action = actionSpinner.getSelectedItemPosition();
            boolean manualSplit = action == 1;
            boolean aiSplit = action == 2;
            boolean aiToc = action == 3;
            boolean aiOperation = aiSplit || aiToc;
            String format = manualSplit || aiSplit ? "zip" : aiToc ? "md" : selectedFormat();
            String target = aiSplit ? selectedFormat() : format;
            String rangeSpec = rangesInput.getText().toString();
            String provider = selectedAiProvider();
            String apiKey = aiOperation ? apiKeyInput.getText().toString() : "";
            String model = aiOperation ? modelInput.getText().toString().trim() : "";
            String depth = selectedTocDepth();
            Uri inputUri = sourceUri;
            String inputName = sourceName;
            statusLabel.setText(aiOperation ? "Contacting AI provider..."
                    : manualSplit ? "Splitting..." : "Converting...");
            actionButton.setEnabled(false);
            executor.execute(() -> {
                try (InputStream input = getContentResolver().openInputStream(inputUri);
                     OutputStream output = getContentResolver().openOutputStream(destination, "w")) {
                    if (input == null || output == null) {
                        throw new IllegalStateException("Could not open the selected document or destination.");
                    }
                    boolean truncated = false;
                    if (manualSplit) {
                        DocumentConverter.split(input, inputName, rangeSpec, output);
                    } else if (aiSplit) {
                        truncated = DocumentConverter.splitSmart(
                                input, inputName, provider, apiKey, model, target, output);
                    } else if (aiToc) {
                        truncated = DocumentConverter.generateAiToc(
                                input, inputName, provider, apiKey, model, depth, output);
                    } else {
                        DocumentConverter.convert(input, inputName, target, output);
                    }
                    String savedFile = action == 3
                            ? DocumentConverter.tocOutputName(inputName)
                            : DocumentConverter.outputName(inputName, format);
                    String suffix = truncated ? " (AI input was shortened to fit its size limit)." : "";
                    runOnUiThread(() -> {
                        statusLabel.setText("Saved " + savedFile + suffix);
                        if (aiOperation) apiKeyInput.setText("");
                        aiDisclosureCheck.setChecked(false);
                        actionButton.setEnabled(true);
                    });
                } catch (Exception error) {
                    String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
                    String failure = aiToc ? "AI TOC failed: "
                            : aiSplit || manualSplit ? "Splitting failed: " : "Conversion failed: ";
                    runOnUiThread(() -> {
                        statusLabel.setText(failure + message);
                        if (aiOperation) apiKeyInput.setText("");
                        actionButton.setEnabled(true);
                    });
                }
            });
        }
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) {
                    String name = cursor.getString(column);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
        }
        String segment = uri.getLastPathSegment();
        return segment == null ? "document" : segment;
    }

    private String selectedFormat() {
        switch (targetSpinner.getSelectedItemPosition()) {
            case 1: return "html";
            case 2: return "md";
            case 3: return "txt";
            case 4: return "docx";
            case 5: return "pdf";
            default: return "epub";
        }
    }

    private String selectedAiProvider() {
        return aiProviderSpinner.getSelectedItemPosition() == 1 ? "claude" : "gemini";
    }

    private String selectedTocDepth() {
        switch (tocDepthSpinner.getSelectedItemPosition()) {
            case 1: return "extremely detailed and exhaustive, with sub-subsections and key topics per section";
            case 2: return "concise, top-level only";
            default: return "detailed, with subsections and key topics";
        }
    }

    private void updateActionControls() {
        int action = actionSpinner.getSelectedItemPosition();
        boolean manualSplit = action == 1;
        boolean aiSplit = action == 2;
        boolean aiToc = action == 3;
        boolean aiOperation = aiSplit || aiToc;
        boolean showTarget = !manualSplit && !aiToc;
        targetLabel.setVisibility(showTarget ? View.VISIBLE : View.GONE);
        targetLabel.setText(aiSplit ? "Output format for each chapter" : "Convert to");
        targetSpinner.setVisibility(showTarget ? View.VISIBLE : View.GONE);
        rangesInput.setVisibility(manualSplit ? View.VISIBLE : View.GONE);
        rangesHint.setVisibility(manualSplit ? View.VISIBLE : View.GONE);
        aiOptions.setVisibility(aiOperation ? View.VISIBLE : View.GONE);
        tocDepthLabel.setVisibility(aiToc ? View.VISIBLE : View.GONE);
        tocDepthSpinner.setVisibility(aiToc ? View.VISIBLE : View.GONE);
        actionButton.setText(manualSplit ? "Split and save ZIP"
                : aiSplit ? "Analyze and save ZIP"
                : aiToc ? "Generate and save TOC" : "Convert and save");
        String extension = sourceName == null ? "" : sourceName.substring(sourceName.lastIndexOf('.') + 1)
                .toLowerCase(java.util.Locale.ROOT);
        if (extension.equals("pdf")) {
            rangesHint.setText("Use 1-based PDF page numbers, such as 1-3,5. Parts keep their original pages.");
        } else if (extension.equals("epub")) {
            rangesHint.setText("Use 1-based chapter numbers in reading order, such as 1-3,5.");
        } else if (extension.equals("docx") || extension.equals("txt") || extension.equals("md")
                || extension.equals("markdown") || extension.equals("html") || extension.equals("htm")) {
            rangesHint.setText("Use top-level heading numbers, such as 1-2,4.");
        } else {
            rangesHint.setText("Splitting is available for PDF, EPUB, DOCX, TXT, Markdown and HTML.");
        }
    }

    private void addSpaced(LinearLayout parent, android.view.View child, int topDp) {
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
}
