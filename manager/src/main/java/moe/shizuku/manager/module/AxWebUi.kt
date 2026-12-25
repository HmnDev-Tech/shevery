package moe.shizuku.manager.module

/** Compatibility facade. Privileged operations always pass through ModuleJsBridge. */
internal object AxWebUi {
    val script = """
        (() => {
          if (window.top !== window || !window.SheveryAxNative) return;
          const native = window.SheveryAxNative;
          let sequence = 0;
          const key = () => '__sheveryAxCallback' + (++sequence);
          const options = o => typeof o === 'string' ? o : JSON.stringify(o && typeof o === 'object' ? o : {});
          const parse = s => JSON.parse(s);
          function exec(command, opts, callback, axeron) {
            if (typeof opts === 'function' || (typeof opts === 'string' && callback == null && !opts.trim().startsWith('{'))) { callback = opts; opts = {}; }
            if (typeof callback === 'string') {
              const name = callback;
              if (!native.axExecAsync(String(command), options(opts), name, false)) {
                if (typeof window[name] === 'function') window[name](-1, '', 'Command unavailable');
              }
              return;
            }
            if (typeof callback === 'function') {
              const name = key();
              window[name] = (code, stdout, stderr) => {
                try { callback(code, stdout, stderr); } finally { delete window[name]; }
              };
              if (!native.axExecAsync(String(command), options(opts), name, false)) {
                window[name](-1, '', 'Command unavailable');
              }
              return;
            }
            const r = parse(native.execWithOptions(String(command), options(opts)));
            return axeron ? JSON.stringify({errno:r.exitCode,stdout:r.stdout,stderr:r.stderr}) : r.stdout + (r.stderr ? '\n' + r.stderr : '');
          }
          function emitter() {
            const events = Object.create(null);
            return {
              on(name, cb) { (events[name] ||= []).push(cb); return this; },
              emit(name, ...args) { (events[name] || []).slice().forEach(cb => cb(...args)); }
            };
          }
          const quote = v => "'" + String(v).replace(/'/g, "'\\''") + "'";
          function spawn(command, args, opts, callback) {
            if (typeof callback === 'string') {
              const argv = typeof args === 'string' ? JSON.parse(args) : args || [];
              if (!Array.isArray(argv)) throw new TypeError('Expected argument array');
              if (!native.axExecAsync([command, ...argv].map(quote).join(' '), options(opts), callback, true)) {
                const c = window[callback];
                if (c && typeof c.emit === 'function') { c.emit('error', {message:'Command unavailable'}); c.emit('exit', -1); }
              }
              return;
            }
            if (!Array.isArray(args)) { opts = args; args = []; }
            const name = key(), child = emitter();
            child.stdout = emitter(); child.stderr = emitter();
            child.on('exit', () => { delete window[name]; });
            window[name] = child;
            if (!native.axExecAsync([command, ...args].map(quote).join(' '), options(opts), name, true)) {
              Promise.resolve().then(() => { child.emit('error', {message:'Command unavailable'}); child.emit('exit', -1); });
            }
            return child;
          }
          const run = (c, opts) => parse(native.execWithOptions(c, options(opts)));
          const common = {
            spawn, toast: m => native.toast(String(m)),
            moduleInfo: () => native.getModuleInfo(),
            fullScreen: enabled => native.axFullScreen(Boolean(enabled)),
            exit: () => native.axExit(),
            readFile: path => { const r = run('cat -- ' + quote(path)); return r.ok ? r.stdout : ''; },
            writeFile: (path, content) => run('cat > ' + quote(path), {stdin:String(content)}).ok,
            listFile: path => { const r = run('ls -1A -- ' + quote(path)); return JSON.stringify(r.ok ? r.stdout.split('\n').filter(Boolean) : []); },
            copyFile: (src, dst) => run('cp -a -- ' + quote(src) + ' ' + quote(dst)).ok,
            moveFile: (src, dst) => run('mv -- ' + quote(src) + ' ' + quote(dst)).ok,
            removeFile: path => run('rm -rf -- ' + quote(path)).ok
          };
          window.ksu = Object.assign({}, common, {exec: (c,o,cb) => exec(c,o,cb,false)});
          window.Axeron = Object.assign({}, common, {exec: (c,o,cb) => exec(c,o,cb,true)});
          window.axeron = window.Axeron;
        })();
    """.trimIndent()
}
