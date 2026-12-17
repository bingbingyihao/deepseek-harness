/** 把文件 gzip 后输出（用于 ssh_upload 传大文件） */
const fs = require('fs');
const zlib = require('zlib');
const [, , src, dst] = process.argv;
if (!src || !dst) { console.error('用法: node tools/gz.cjs <src> <dst.gz>'); process.exit(1); }
const buf = fs.readFileSync(src);
const out = zlib.gzipSync(buf, { level: 9 });
fs.writeFileSync(dst, out);
console.log(`${src} (${buf.length}B) -> ${dst} (${out.length}B)`);