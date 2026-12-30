(function () {
    "use strict";

    var bridge = window.BeaconBridge;
    var container = document.getElementById("terminal");
    var tabs = new Map();
    var activeTab = null;
    var fitPaused = false, compact = false, fitTimer = 0;
    var screenReaderMode = false;

    function bytesToBase64(bytes) {
        var binary = "";
        for (var i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
        return btoa(binary);
    }

    function utf8ToBase64(text) {
        return bytesToBase64(new TextEncoder().encode(text));
    }

    function base64ToBytes(value) {
        var raw = atob(value || "");
        var bytes = new Uint8Array(raw.length);
        for (var i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
        return bytes;
    }

    function base64ToString(value) {
        return new TextDecoder().decode(base64ToBytes(value));
    }

    function create(id, fontSize) {
        var root = document.createElement("div");
        root.style.cssText = "position:absolute;inset:0;visibility:hidden";
        container.appendChild(root);
        var replay = false, scheduled = false, revision = 0;
        var reportedCols, reportedRows;
        function fit() {
            if (fitPaused || container.clientWidth === 0 || container.clientHeight === 0) return;
            var buffer = terminal.buffer.active;
            var following = buffer.viewportY === buffer.baseY;
            var lineHeight = compact ? 1 : 1.15;
            if (terminal.options.lineHeight !== lineHeight) terminal.options.lineHeight = lineHeight;
            fitAddon.fit();
            if (following && buffer.viewportY !== buffer.baseY) terminal.scrollToBottom();
            if (reportedCols === terminal.cols && reportedRows === terminal.rows) return;
            reportedCols = terminal.cols;
            reportedRows = terminal.rows;
            bridge.resize(id, reportedCols, reportedRows);
        }

        function screenText(history) {
            var buffer = terminal.buffer.active, lines = [], end = history ? buffer.length : buffer.viewportY + terminal.rows;
            for (var row = history ? Math.max(0, end - 200) : buffer.viewportY; row < end; row++) {
                var line = buffer.getLine(row), text = line ? line.translateToString(false) : "";
                if (line && line.isWrapped && lines.length) lines[lines.length - 1] += text; else lines.push(text);
            }
            for (var i = 0; i < lines.length; i++) lines[i] = lines[i].replace(/\s+$/, "");
            while (lines.length && !lines[lines.length - 1]) lines.pop();
            return lines.join("\n");
        }

        function cellAt(x, y) {
            var rect = screen && screen.getBoundingClientRect();
            if (!rect || !rect.width || !rect.height || x < rect.left || x >= rect.right || y < rect.top || y >= rect.bottom) return null;
            return { col: Math.floor((x - rect.left) * terminal.cols / rect.width), row: terminal.buffer.active.viewportY + Math.floor((y - rect.top) * terminal.rows / rect.height) };
        }

        function leadCell(line, col) {
            var cell = line && line.getCell(col), previous = cell && cell.getWidth() === 0 && col > 0 && line.getCell(col - 1);
            if (previous && previous.getWidth() === 2) { col -= 1; cell = previous; }
            return { col: col, cell: cell };
        }

        function wordAt(x, y) {
            var pos = cellAt(x, y), line = pos && terminal.buffer.active.getLine(pos.row), separators = terminal.options.wordSeparator || "";
            if (!line) return null;
            var lead = leadCell(line, pos.col), start = lead.col, end;
            function isWord(value) {
                var chars = value && value.getChars();
                return value && value.getWidth() > 0 && chars && chars.trim() !== "" && separators.indexOf(chars) < 0;
            }
            if (!isWord(lead.cell)) return null;
            end = start + Math.max(1, lead.cell.getWidth());
            while (start > 0 && isWord((lead = leadCell(line, start - 1)).cell)) start = lead.col;
            while (end < terminal.cols && isWord((lead = leadCell(line, end)).cell)) end = lead.col + Math.max(1, lead.cell.getWidth());
            return { col: start, row: pos.row, len: end - start, start: pos.row * terminal.cols + start, end: pos.row * terminal.cols + end };
        }

        function selectTo(word, x, y) {
            var pos = word && cellAt(x, y), line = pos && terminal.buffer.active.getLine(pos.row);
            if (!line) return;
            var lead = leadCell(line, pos.col), at = pos.row * terminal.cols + lead.col;
            var start = Math.min(word.start, at), end = Math.max(word.end, at + Math.max(1, lead.cell ? lead.cell.getWidth() : 1));
            terminal.select(start % terminal.cols, Math.floor(start / terminal.cols), end - start);
        }

        function bindTouch() {
            var touch = null;
            function stop(event, active) {
                if (!active) return;
                if (event.cancelable) event.preventDefault();
                event.stopPropagation();
            }
            root.addEventListener("contextmenu", function (event) { event.preventDefault(); });
            root.addEventListener("touchstart", function (event) {
                clearTimeout(touch && touch.timer);
                if (event.touches.length !== 1) { touch = null; return; }
                var at = event.touches[0]; touch = { x: at.clientX, y: at.clientY, active: false, word: null, timer: 0 };
                var current = touch;
                current.timer = setTimeout(function () {
                    if (touch !== current || current.active) return;
                    current.active = true; current.word = wordAt(current.x, current.y);
                    if (current.word) {
                        terminal.select(current.word.col, current.word.row, current.word.len);
                        bridge.select();
                    } else terminal.clearSelection();
                }, 400);
            }, { capture: true, passive: true });
            root.addEventListener("touchmove", function (event) {
                var at = touch && event.touches[0];
                if (!at) return;
                if (!touch.active) {
                    var dx = at.clientX - touch.x, dy = at.clientY - touch.y;
                    if (dx * dx + dy * dy >= 100) { clearTimeout(touch.timer); touch = null; }
                    return;
                }
                stop(event, !!touch.word);
                selectTo(touch.word, at.clientX, at.clientY);
            }, { capture: true, passive: false });
            ["touchend", "touchcancel"].forEach(function (name) {
                root.addEventListener(name, function (event) {
                    if (!touch) return;
                    var active = touch.active; clearTimeout(touch.timer); touch = null;
                    stop(event, active);
                }, { capture: true, passive: false });
            });
        }

        var terminal = new Terminal({
            cursorBlink: false,
            fontFamily: "ui-monospace, Menlo, Consolas, monospace",
            fontSize: fontSize,
            lineHeight: 1.15,
            scrollback: 1000,
            allowTransparency: false,
            theme: {
                background: "#151C22",
                foreground: "#F4EEE5",
                cursor: "#D4AF37",
                selectionBackground: "#52606D"
            }
        });
        var fitAddon = new FitAddon.FitAddon();
        terminal.loadAddon(fitAddon);
        terminal.open(root);
        var screen = root.querySelector(".xterm-screen");
        // xterm sends a soft keyboard's text from a timer, outside its event: only its own signal, fired right before
        // the data, tells a person's typing or paste from the terminal's answers to the shell.
        var user = false;
        terminal._core.coreService.onUserInput(function () { user = true; });
        terminal.onData(function (data) {
            var typed = user;
            user = false;
            if (!replay) bridge.input(id, utf8ToBase64(data), typed);
        });
        terminal.onBinary(function (data) {
            if (!replay) bridge.binary(id, btoa(data));
        });
        var lastSnapshot = -Infinity;
        terminal.onWriteParsed(function () {
            if (scheduled) return;
            scheduled = true;
            function capture() {
                scheduled = false;
                if (tabs.get(id) !== instance || replay) return;
                lastSnapshot = performance.now();
                bridge.snapshot(id, screenText(true).slice(-65536));
            }
            var wait = 250 - (performance.now() - lastSnapshot);
            if (wait > 0) setTimeout(capture, Math.ceil(wait));
            else requestAnimationFrame(capture);
        });
        bindTouch();
        fit();
        var instance = {
            show: function (selected, size) {
                if (terminal.options.fontSize !== size) { terminal.options.fontSize = size; fit(); }
                root.style.visibility = selected ? "visible" : "hidden";
                if (!selected) terminal.blur();
            },
            fit: fit,
            screenReaderMode: function (enabled) { terminal.options.screenReaderMode = enabled; },
            focus: function () { terminal.focus(); },
            copy: function () { return utf8ToBase64(terminal.hasSelection() ? terminal.getSelection() : screenText(false)); },
            paste: function (value) { terminal.paste(base64ToString(value)); },
            write: function (value, replace, prefix) {
                var bytes = base64ToBytes(value);
                if (!replace) { terminal.write(bytes); return; }
                var generation = ++revision;
                replay = true;
                var start = new TextEncoder().encode("\x1bc" + base64ToString(prefix));
                var frame = new Uint8Array(start.length + bytes.length);
                frame.set(start);
                frame.set(bytes, start.length);
                terminal.write(frame, function () {
                    if (generation !== revision || !tabs.has(id)) return;
                    replay = false;
                    requestAnimationFrame(function () { if (tabs.has(id)) bridge.painted(id); });
                });
            },
            dispose: function () { terminal.dispose(); root.remove(); }
        };
        return instance;
    }

    // Only a size that stands still is one: the shell draws its screen again for each, and "paused" can arrive after the keyboard began to move.
    function scheduleFit() {
        clearTimeout(fitTimer);
        if (!fitPaused) fitTimer = setTimeout(function () { tabs.forEach(function (tab) { tab.fit(); }); }, 60);
    }
    if (typeof ResizeObserver !== "undefined") new ResizeObserver(scheduleFit).observe(container);
    window.addEventListener("resize", scheduleFit);
    window.BeaconTerminal = {
        screenReaderMode: function (enabled) {
            screenReaderMode = enabled;
            if (activeTab) activeTab.screenReaderMode(enabled);
        },
        layout: function (paused, short) {
            fitPaused = paused;
            compact = short;
            scheduleFit();
        },
        show: function (id, fontSize) {
            if (!tabs.has(id)) tabs.set(id, create(id, fontSize));
            var active = tabs.get(id);
            if (activeTab !== active) {
                if (activeTab) activeTab.screenReaderMode(false);
                activeTab = active;
                activeTab.screenReaderMode(screenReaderMode);
            }
            tabs.forEach(function (tab) { tab.show(tab === active, fontSize); });
        },
        close: function (id) {
            var tab = tabs.get(id);
            if (!tab) return;
            tabs.delete(id);
            if (tab === activeTab) activeTab = null;
            tab.dispose();
        },
        copyTextBase64: function (id) { return tabs.has(id) ? tabs.get(id).copy() : ""; },
        pasteBase64: function (id, value) { if (tabs.has(id)) tabs.get(id).paste(value); },
        focus: function (id) { if (tabs.has(id)) tabs.get(id).focus(); },
        write: function (value, id, replace, prefix) {
            var tab = tabs.get(id);
            if (tab) tab.write(value, replace, prefix);
        },
        clear: function () {
            activeTab = null;
            tabs.forEach(function (tab) { tab.dispose(); });
            tabs.clear();
        }
    };
    bridge.ready();
})();
