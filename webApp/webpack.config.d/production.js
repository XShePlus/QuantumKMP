if (config.mode === "production") {
    // Source maps add roughly 1.5 MB to the deployable Wasm bundle and are not needed at runtime.
    config.devtool = false;

    // Stable logical names let index.html preload the compressed sidecars before Webpack starts.
    // The production distribution stores these as *.gz and inflates them in the browser.
    config.output.assetModuleFilename = "[name][ext]";

    // The entry script is executed from a Blob URL after browser-side gzip decompression.
    // Keep runtime asset URLs relative to the document instead of deriving them from that Blob.
    config.output.publicPath = "";
}
