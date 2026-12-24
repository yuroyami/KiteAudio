// Kotlin's WASI launcher does not preopen a directory for filesystem tests.
// Expose the test task's writable build directory as the current directory, and a folder of it as the root.
// PreopenTest reads the files below, which tell the two apart.
const wasi = require("node:wasi");
const { syncBuiltinESMExports } = require("node:module");
const { mkdirSync, writeFileSync } = require("node:fs");
const { join } = require("node:path");
const directory = process.env.AUDIOKODEC_WASI_TEST_DIRECTORY;
if (!directory) throw new Error("the WASI test directory was not configured");

const root = join(directory, "root");
mkdirSync(join(directory, "preopen-sub"), { recursive: true });
mkdirSync(root, { recursive: true });
writeFileSync(join(directory, "preopen.txt"), "current");
writeFileSync(join(directory, "preopen-sub", "preopen.txt"), "current sub");
writeFileSync(join(root, "preopen.txt"), "root");

const OriginalWASI = wasi.WASI;
wasi.WASI = class extends OriginalWASI {
    constructor(options) {
        super({ ...options, preopens: { ".": directory, "/": root } });
    }
};
syncBuiltinESMExports();
