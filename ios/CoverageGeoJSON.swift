// Copyright (C) 2026 Upstate Information Systems, LLC (hello@upstateinformationsystems.com)
// GPL-3.0-or-later. SPDX-License-Identifier: GPL-3.0-or-later

import SwiftUI
import UIKit

/// t_3b34333e — coverage-layer hand-off for the CHOSEN server.
///
/// Server is the single source: <base>/grid.geojson (application/geo+json,
/// 300 m / ~984 ft cells). On iPhone there is no deep link the official app
/// can fetch by itself (the remote-URL import path was removed upstream,
/// Meshtastic-Apple #2129, for SSRF hardening) — Meshtastic-Apple imports a
/// LOCAL FILE via Open In / share sheet (#2056). So the sheet is honest
/// instructions + real actions: Copy URL (for the Android/Desktop app's
/// auto-refreshing Network Layer), Save to Files, and Add to Meshtastic
/// (download now + share sheet — one tap on the Meshtastic icon).
enum CoverageGeoJSON {

    static func url(serverBase: String) -> URL? {
        guard !serverBase.isEmpty else { return nil }
        var b = serverBase
        while b.hasSuffix("/") { b.removeLast() }
        return URL(string: b + "/grid.geojson")
    }

    /// The filename doubles as the Meshtastic layer display name.
    static func fileName(regionCode: String) -> String {
        let r = regionCode.isEmpty ? "wardriving" : regionCode.lowercased()
        return "\(r)-coverage.geojson"
    }

    /// Fetch the server bytes VERBATIM to a temp file and return its URL.
    /// Validated the same way Android does: non-trivial body starting with
    /// '{' (a FeatureCollection, not an error page).
    static func fetch(serverBase: String, regionCode: String) async throws -> URL {
        guard let url = url(serverBase: serverBase) else { throw URLError(.badURL) }
        var req = URLRequest(url: url)
        req.timeoutInterval = 60
        let (data, resp) = try await URLSession.shared.data(for: req)
        if let h = resp as? HTTPURLResponse, !(200...299).contains(h.statusCode) {
            throw URLError(.badServerResponse)
        }
        guard data.count >= 64, data.first == UInt8(ascii: "{") else {
            throw URLError(.cannotParseResponse)
        }
        let f = FileManager.default.temporaryDirectory
            .appendingPathComponent(fileName(regionCode: regionCode))
        try data.write(to: f, options: .atomic)
        return f
    }
}

/// .sheet(item:) needs Identifiable payloads.
private struct AnyURL: Identifiable {
    let url: URL
    var id: String { url.absoluteString }
}

/// System share sheet — the sanctioned "Open in Meshtastic" path on iOS.
private struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }
    func updateUIViewController(_ vc: UIActivityViewController, context: Context) {}
}

/// System export picker (Save to Files).
private struct DocumentExporter: UIViewControllerRepresentable {
    let fileURLs: [URL]
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        UIDocumentPickerViewController(forExporting: fileURLs, asCopy: true)
    }
    func updateUIViewController(_ vc: UIDocumentPickerViewController, context: Context) {}
}

struct CoverageGeoJSONSheet: View {
    let survey: SurveyController
    @Environment(\.dismiss) private var dismiss
    @State private var busy = false
    @State private var errorText: String?
    @State private var shareURL: AnyURL?
    @State private var saveURL: AnyURL?

    private var urlString: String {
        CoverageGeoJSON.url(serverBase: survey.settings.serverBase)?.absoluteString
            ?? "Pick a server first"
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                Text("Coverage layer in Meshtastic").font(.headline)
                Text(urlString)
                    .font(.system(.footnote, design: .monospaced))
                    .textSelection(.enabled)
                Text("""
                The official iPhone app imports the layer from a LOCAL FILE — \
                there is no remote link it can add by itself.

                1. Add to Meshtastic — downloads, then opens the share \
                sheet; tap the Meshtastic icon once and the coverage lands \
                on its map.

                2. Save to Files — keeps a copy; reopen later from Files → \
                Share → Meshtastic.

                3. Copy the URL for the Android/Desktop app: Map → Layers → \
                Add Network Layer — that layer refreshes itself from this \
                address.
                """)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                if let e = errorText {
                    Text(e).font(.footnote).foregroundStyle(.red)
                        .accessibilityIdentifier("coverageError")
                }
                HStack(spacing: 18) {
                    Button {
                        UIPasteboard.general.string = urlString
                    } label: {
                        Label("Copy URL", systemImage: "doc.on.doc")
                    }
                    .accessibilityIdentifier("coverageCopyURL")
                    Button {
                        download { saveURL = AnyURL(url: $0) }
                    } label: {
                        Label("Save to Files", systemImage: "folder")
                    }
                    .accessibilityIdentifier("coverageSaveFiles")
                    Button {
                        download { shareURL = AnyURL(url: $0) }
                    } label: {
                        Label("Add to Meshtastic", systemImage: "square.and.arrow.up")
                    }
                    .accessibilityIdentifier("coverageAddMeshtastic")
                }
                Spacer()
            }
            .padding()
            .navigationTitle("Coverage GeoJSON")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
            }
            .overlay { if busy { ProgressView().controlSize(.large) } }
            .sheet(item: $shareURL) { ShareSheet(items: [$0.url]) }
            .sheet(item: $saveURL) { DocumentExporter(fileURLs: [$0.url]) }
        }
    }

    /// Fetch once, then hand the temp file to the requested presenter.
    private func download(into present: @escaping (URL) -> Void) {
        guard !busy else { return }
        busy = true
        errorText = nil
        Task {
            do {
                let f = try await CoverageGeoJSON.fetch(
                    serverBase: survey.settings.serverBase,
                    regionCode: survey.settings.activeRegionCode)
                await MainActor.run { busy = false; present(f) }
            } catch {
                await MainActor.run {
                    busy = false
                    errorText = "Download failed — check the network/server"
                }
            }
        }
    }
}
