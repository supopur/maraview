// Local stand-in for the CDN container: node serve-local.js <dir> <port>
const http = require('http'), fs = require('fs'), path = require('path');
const [dir, port] = [process.argv[2], Number(process.argv[3] || 8766)];
http.createServer((q, r) => {
  const f = path.join(dir, path.normalize(q.url.split('?')[0]).replace(/^(\.\.[/\\])+/, ''));
  fs.readFile(f, (e, d) => {
    const h = {'Access-Control-Allow-Origin': '*', 'Cache-Control': 'no-cache'};
    if (e) { r.writeHead(404, h); return r.end(); }
    r.writeHead(200, {...h, 'Content-Type': f.endsWith('.json') ? 'application/json' : 'text/javascript'}); r.end(d);
  });
}).listen(port, '127.0.0.1');
