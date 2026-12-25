# Morphix for Android

This is a native Android companion to `projects/morphix`. It uses Android's
document picker and writes converted files directly to a location selected by
the user; it does not upload documents or require storage permissions.

## Supported conversion

- Input: PDF, DOCX, DRM-free MOBI/PRC, EPUB, TXT, Markdown, HTML
- Output: PDF, DOCX, EPUB, HTML, Markdown, TXT
- MOBI/PRC text is decoded from PalmDOC compression and packaged as an EPUB.
  Encrypted/DRM-protected books are rejected.
- AZW3 is not supported: the Flask app relies on KindleUnpack, an external
  runtime dependency that is not included in this local Android converter.
- PDF files can be converted using selectable text; pages without extractable
  text are OCR'd on-device with the bundled Latin text-recognition model.
  Password-protected PDFs are not supported.
- DOCX paragraphs, heading styles, and simple tables are converted. Embedded
  body and table-cell images are included in DOCX, EPUB, HTML, and PDF output;
  Markdown uses data URIs and plain text uses an alt-text label.
- EPUB images referenced by chapter XHTML are included in converted output.
  Standalone HTML preserves base64-embedded images; sibling-file and remote
  image URLs are not fetched.
- DOCX export preserves paragraphs, heading styles, simple tables, and embedded
  images in both body paragraphs and table cells.
- PDF export includes wrapped text, headings, simple tables, and embedded
  raster images; original page layout and detailed formatting are not preserved.
- Split PDF files using 1-based page ranges, EPUBs using chapter ranges in
  reading order, or DOCX, TXT, Markdown and HTML at top-level headings.
  Selected parts are saved together in one ZIP. MOBI/PRC splitting is not
  supported.

This native version focuses on local conversion. Detailed formatting is not
preserved. Splitting heading-based documents re-renders text, headings, and
tables, so images and other formatting are not preserved. EPUB archive images
and standalone HTML base64 images are preserved; PDF, MOBI, and other
HTML-linked images are not.

## Build

Open the `android/morphix` directory in Android Studio and build the `app`
module, or run `./gradlew :app:assembleDebug` here. The project uses Android
Gradle Plugin 8.7.3, Java 17, and Android SDK 35. The debug APK is written to
`app/build/outputs/apk/debug/app-debug.apk`.

To build a signed release APK, run `./gradlew :app:assembleRelease`. This uses
`~/.android/morphix-release.properties` and the keystore it references. Keep
both files private, back them up securely, and never commit them; the same key
is required to sign future updates.
