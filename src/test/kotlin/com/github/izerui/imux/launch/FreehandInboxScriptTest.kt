package com.github.izerui.imux.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class FreehandInboxScriptTest {
    @Test fun `原生 Freehand 忙碌时直接交给 Agent，空闲时开轮，保留草稿`() {
        val python = Path.of(System.getProperty("user.home"), ".local/share/uv/tools/freehand-ai/bin/python3")
        assumeTrue(Files.isExecutable(python))
        val probe = """
            import os, threading, types
            from freehand.ui import Interactive
            import imux_inbox
            assert "IMUX_FREEHAND_INBOX" not in os.environ
            assert hasattr(Interactive.run, "__wrapped__")
            ui = Interactive.__new__(Interactive)
            ui.queue_lock = threading.RLock()
            ui.prompt = types.SimpleNamespace(left="draft")
            ui.queued, queued, started = [], [], []
            ui.agent = types.SimpleNamespace(queue_message=queued.append)
            ui.renderer = types.SimpleNamespace(user=lambda text: None)
            ui.start_turn = started.append
            ui.busy = True
            imux_inbox.hand_over(ui, "busy")
            ui.busy = False
            imux_inbox.hand_over(ui, "!literal")
            assert queued == ["busy"]
            assert started == ["!literal"]
            assert ui.prompt.left == "draft"
        """.trimIndent()
        val process = ProcessBuilder(python.toString(), "-B", "-c", probe).apply {
            environment()["PYTHONPATH"] = Path.of("src/main/freehand").toAbsolutePath().toString()
            environment()["IMUX_FREEHAND_INBOX"] = "1"
            environment()["IMUX_SESSION_URL"] = "http://127.0.0.1:1/test"
            environment()["IMUX_SESSION_TOKEN"] = "test"
            redirectErrorStream(true)
        }.start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        assertEquals(process.inputStream.bufferedReader().readText(), 0, process.exitValue())
    }
}
