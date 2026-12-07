# imux 内置 MCP 工具说明

由 `PromptReviewDumpTest` 随测试生成，不要手改。以下是各服务向智能体公开的工具说明、输入参数和标记原文。

## imux_code

````text
[
  {
    "name": "find_references",
    "description": "Use it before changing a function, method, type, field, variable, or constant, and when reviewing or debugging code that uses it. Unlike text search, which only matches names that look alike, it resolves each usage to the symbol it really means through the IDE's Find Usages index; nothing needs to be installed on your side. Locate the symbol with `file` and `line` (1-based; its declaration or any line that uses it), plus `symbol` (the name as written there) or `column`. Positions from search results or compiler errors can be passed as they are. Returns each usage with its line text and the function or class it sits in, plus the related `tests` (and `tested_code` when it is itself a test). Marks: `in_comment`, `in_test`, `access` (read or write), `via_alias` (through a renaming import), and `references_via_overridden` (calls through an interface or base method it implements, which may run this code too). Framework calls are marked `implicit_usage` only where the IDE recognizes them, so a missing mark proves nothing. Mentions in files the IDE cannot analyze are listed as `unanalyzed_mentions`; check those yourself. Before concluding: only what the IDE resolves statically is shown — uses through reflection, names built from strings, and generated code are not, so an empty result does not mean unused. `unresolved` usually means the IDE lacks that library's SDK or dependency; `language_not_supported` means fall back to your own tools; `overrides_incomplete` means check the type's interfaces yourself; an entry without `in_test` is not proven to be production code.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "file": {
          "type": "string",
          "description": "File path, relative to the project root or absolute."
        },
        "line": {
          "type": "integer",
          "minimum": 1,
          "description": "1-based line where the symbol is declared or used."
        },
        "symbol": {
          "type": "string",
          "description": "Name of the symbol as written on that line. Preferred over column."
        },
        "column": {
          "type": "integer",
          "minimum": 1,
          "description": "1-based column of the symbol name. Used alone when symbol is omitted; together with symbol it picks among several occurrences of that name on the line (e.g. two overloads), nearest first."
        },
        "include_libraries": {
          "type": "boolean",
          "description": "Also include dependencies and SDKs: usages inside them, and library callees (by default only counted in library_callees_omitted). Default false: project sources only."
        },
        "max_results": {
          "type": "integer",
          "minimum": 1,
          "maximum": 1000,
          "description": "Upper bound on returned entries. Default 200; results beyond it set truncated=true."
        }
      },
      "required": [
        "file",
        "line"
      ]
    },
    "annotations": {
      "readOnlyHint": true
    },
    "_meta": {
      "anthropic/alwaysLoad": true
    }
  },
  {
    "name": "call_hierarchy",
    "description": "Use it before changing a function or method, and when tracing how a behavior is reached. Unlike text search, which only finds lines that mention the name, it follows real calls up (`direction: callers`, default 3 levels) or down (`callees`, default 1), including calls through interfaces, base methods, and renaming imports; nothing needs to be installed on your side. Locate the symbol with `file` and `line` (1-based; its declaration or any line that uses it), plus `symbol` (the name as written there) or `column`. Positions from search results or compiler errors can be passed as they are. Every node carries its file, line, and column, so any node can be queried again. Marks: `via` (called through an interface or base method — check which object is actually passed), `referenced_without_calling` (only passed as a value, such as a callback; not walked further), and `implicit_usage` (a framework calls it, so the chain may end there and still be in use). Callers in files the IDE cannot analyze are listed as `unanalyzed_mentions`; nodes marked `not_expanded` or `unanalyzed_not_checked` were cut off by time or size — query them again if they matter. Before concluding: only what the IDE resolves statically is shown — uses through reflection, names built from strings, and generated code are not, so an empty result does not mean unused. `unresolved` usually means the IDE lacks that library's SDK or dependency; `language_not_supported` means fall back to your own tools; `overrides_incomplete` means check the type's interfaces yourself; an entry without `in_test` is not proven to be production code.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "file": {
          "type": "string",
          "description": "File path, relative to the project root or absolute."
        },
        "line": {
          "type": "integer",
          "minimum": 1,
          "description": "1-based line where the symbol is declared or used."
        },
        "symbol": {
          "type": "string",
          "description": "Name of the symbol as written on that line. Preferred over column."
        },
        "column": {
          "type": "integer",
          "minimum": 1,
          "description": "1-based column of the symbol name. Used alone when symbol is omitted; together with symbol it picks among several occurrences of that name on the line (e.g. two overloads), nearest first."
        },
        "include_libraries": {
          "type": "boolean",
          "description": "Also include dependencies and SDKs: usages inside them, and library callees (by default only counted in library_callees_omitted). Default false: project sources only."
        },
        "max_results": {
          "type": "integer",
          "minimum": 1,
          "maximum": 1000,
          "description": "Upper bound on returned entries. Default 200; results beyond it set truncated=true."
        },
        "direction": {
          "type": "string",
          "enum": [
            "callers",
            "callees"
          ],
          "description": "callers: who calls it; callees: what it calls and uses."
        },
        "depth": {
          "type": "integer",
          "minimum": 1,
          "maximum": 6,
          "description": "Levels to expand. Default 3 for callers, 1 for callees."
        }
      },
      "required": [
        "file",
        "line",
        "direction"
      ]
    },
    "annotations": {
      "readOnlyHint": true
    },
    "_meta": {
      "anthropic/alwaysLoad": true
    }
  },
  {
    "name": "type_hierarchy",
    "description": "Use it before changing a method signature, an interface, or a base class, and to find which implementation can actually run. A declaration names only its direct parents; this walks the whole inheritance through the IDE's index, up (`direction: supers`: what it overrides, implements, or extends) or down (`implementations`: what overrides, implements, or extends it). Members that override or implement each other must change together. Locate the symbol with `file` and `line` (1-based; its declaration or any line that uses it), plus `symbol` (the name as written there) or `column`. Positions from search results or compiler errors can be passed as they are. Before concluding: only what the IDE resolves statically is shown — uses through reflection, names built from strings, and generated code are not, so an empty result does not mean unused. `unresolved` usually means the IDE lacks that library's SDK or dependency; `language_not_supported` means fall back to your own tools; `overrides_incomplete` means check the type's interfaces yourself; an entry without `in_test` is not proven to be production code.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "file": {
          "type": "string",
          "description": "File path, relative to the project root or absolute."
        },
        "line": {
          "type": "integer",
          "minimum": 1,
          "description": "1-based line where the symbol is declared or used."
        },
        "symbol": {
          "type": "string",
          "description": "Name of the symbol as written on that line. Preferred over column."
        },
        "column": {
          "type": "integer",
          "minimum": 1,
          "description": "1-based column of the symbol name. Used alone when symbol is omitted; together with symbol it picks among several occurrences of that name on the line (e.g. two overloads), nearest first."
        },
        "include_libraries": {
          "type": "boolean",
          "description": "Also include dependencies and SDKs: usages inside them, and library callees (by default only counted in library_callees_omitted). Default false: project sources only."
        },
        "max_results": {
          "type": "integer",
          "minimum": 1,
          "maximum": 1000,
          "description": "Upper bound on returned entries. Default 200; results beyond it set truncated=true."
        },
        "direction": {
          "type": "string",
          "enum": [
            "supers",
            "implementations"
          ],
          "description": "supers: what it overrides, implements, or extends; implementations: what overrides, implements, or extends it."
        }
      },
      "required": [
        "file",
        "line",
        "direction"
      ]
    },
    "annotations": {
      "readOnlyHint": true
    },
    "_meta": {
      "anthropic/alwaysLoad": true
    }
  },
  {
    "name": "file_outline",
    "description": "Use it first when you open an unfamiliar or long file, instead of reading it top to bottom, to decide where to look. It comes from the IDE's structure view: nothing needs to be installed on your side, and it works while the IDE is still indexing (then without parents, marked `supers_skipped`). Returns each declaration as a tree with its signature, kind, line, column, and end line; types also list the parents they declare (`supers`) with file and line. Pass any entry's `line`, `column`, and plain name as `symbol` to `find_references`, `call_hierarchy`, or `type_hierarchy`. It is an overview, not the code: read in full whatever you will change or draw a conclusion about. Inherited members and local variables are not listed, and missing `supers` does not mean there are no parents. Answers `language_not_supported` for file types without a structure view.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "file": {
          "type": "string",
          "description": "File path, relative to the project root or absolute."
        },
        "max_results": {
          "type": "integer",
          "minimum": 1,
          "maximum": 1000,
          "description": "Upper bound on returned nodes. Default 1000; nodes beyond it set truncated=true."
        }
      },
      "required": [
        "file"
      ]
    },
    "annotations": {
      "readOnlyHint": true
    },
    "_meta": {
      "anthropic/alwaysLoad": true
    }
  }
]
````

## imux_session

````text
[
  {
    "name": "get_pair_status",
    "description": "Read whether pair programming is on for this terminal's own session, which partner agent reviews it, whether a review is running, whether that review is a one-time review rather than continuous pairing (one_time_review; enabled stays false during it), and which agent will review once after this turn (scheduled_reviewer). The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {}
    },
    "annotations": {
      "readOnlyHint": true,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "enable_pair_programming",
    "description": "Turn on pair programming for this terminal's own session: after each turn a partner agent reviews the changes and sends feedback back into this session (each one opens with a copilot-review header and is not a user request). Use only when the user asks for it. Omit agent to use the configured default partner. Switching to another partner cancels a running review. The current turn is reviewed too once it ends. The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "agent": {
          "type": "string",
          "enum": [
            "claude",
            "codex",
            "pi"
          ],
          "description": "Partner agent CLI name; must be enabled in imux."
        }
      }
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "review_once",
    "description": "Have a partner agent (the copilot) review this session's work once. Use when the user asks for a copilot or partner review of the task, e.g. \"review it with the copilot\". The review starts when your current turn ends, so call it once, then finish the task and end your turn as usual; the reviewer's feedback comes back into this session as a new message that opens with a copilot-review header: it is not a user request, so verify it before acting, and the user's decisions take precedence over it. It does not turn on continuous pair programming; if pair programming is already on, this turn is reviewed anyway and the outcome is already_paired. Do not call it again while addressing the reviewer's feedback: that request has been fulfilled, and such calls return skipped_feedback_turn. If the user changes their mind, call disable_pair_programming to cancel the scheduled review. Omit agent to use the configured default partner. The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "agent": {
          "type": "string",
          "enum": [
            "claude",
            "codex",
            "pi"
          ],
          "description": "Partner agent CLI name; must be enabled in imux."
        },
        "instruction": {
          "type": "string",
          "description": "Optional extra request for the reviewer this time, e.g. what to focus on. Pass on what the user asked for; do not invent one."
        }
      }
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "report_progress",
    "description": "Proactively report estimated progress for this terminal's current work whenever meaningful progress occurs, waiting begins, or subagent results arrive. No fixed report count. No plan or steps are required. Send percent (integer 0..100) and message (current action). The plugin saves these two values directly for this terminal session; it does not read the CLI transcript or require a context, identity, or revision call. If work is already finished, report 100. Otherwise report your current estimate; update it as work advances, not on a timer or every tool call. Only the main conversation aggregates these updates; subagents must not overwrite them. Describe waiting for relevant subagents in message, but exclude independent background services and copilot review. This is an estimate, not remaining time or a completion signal. The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "percent": {
          "type": "integer",
          "minimum": 0,
          "maximum": 100
        },
        "message": {
          "type": "string",
          "minLength": 1,
          "maxLength": 200
        }
      },
      "required": [
        "percent",
        "message"
      ]
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "disable_pair_programming",
    "description": "Turn off pair programming for this terminal's own session and cancel a running review, including a one-time review scheduled with review_once that has not started yet (this works even when pair programming is off). Call only when the user explicitly asks to turn it off or cancel the review; never to skip, avoid or end a review of your own work. The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {}
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "get_read_aloud_status",
    "description": "Read whether read-aloud is on for this terminal's own session (the IDE speaks the assistant's replies through the computer's speakers), whether it is speaking right now, whether the user stopped it with a spoken command (stopped_for_user: the rest of this reply is skipped until the user's next message is sent), and the last failure if any. The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {}
    },
    "annotations": {
      "readOnlyHint": true,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "enable_read_aloud",
    "description": "Turn on read-aloud for this terminal's own session: from now on the IDE speaks each new piece of the assistant's reply text through the computer's speakers (code blocks and tables are skipped). Only one session is read aloud at a time; turning it on here turns it off elsewhere. Use only when the user asks to have replies read aloud, e.g. \"read it to me\", \"念给我听\". The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {}
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "disable_read_aloud",
    "description": "Turn off read-aloud for this terminal's own session and stop speaking immediately. Use when the user asks to stop reading aloud, e.g. \"stop reading\", \"别念了\". The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {}
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "continuous_dictation",
    "description": "Read or change the computer-wide continuous dictation preference shared by Settings and session context menus. Omit enabled to read it; true keeps listening after sending, false stops dictation after the next dictated message is sent. Change only when the user asks. This does not start the microphone, immediately stop recording, change auto-send, or record phone audio. The returned preference is not the microphone's running status. The session is determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "enabled": {
          "type": "boolean",
          "description": "Whether to keep listening after sending. Omit to query without changing."
        }
      }
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  }
]
````

## imux_mobile

````text
[
  {
    "name": "get_mobile_status",
    "description": "Read this terminal's current mobile binding, connection and media limits. Binding can change at any time.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {}
    },
    "annotations": {
      "readOnlyHint": true,
      "destructiveHint": false,
      "idempotentHint": true,
      "openWorldHint": false
    }
  },
  {
    "name": "send_image",
    "description": "Send an existing local image to this terminal's bound mobile chat as an image. Use only when the user requests delivery: it sends to a real person's chat and cannot be taken back. Media rejection automatically falls back to a file once when possible. Check outcome and delivered_as; accepted only means the platform took the message, not that anyone read it. Never retry when the outcome is unknown — the first attempt may have gone through, and a retry would send it twice — and do not repeat a successful file fallback. Recipients are determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "path": {
          "type": "string",
          "description": "Absolute path of an existing local file, after writing is complete."
        },
        "file_name": {
          "type": "string",
          "description": "Optional name to show the recipient instead of the file's own name."
        }
      },
      "required": [
        "path"
      ]
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": true,
      "idempotentHint": false,
      "openWorldHint": true
    }
  },
  {
    "name": "send_video",
    "description": "Send an existing local video using the bound channel's delivery mode. DingTalk sends a file attachment directly, without duration or thumbnail. Check delivered_as; a file attachment is not a native video message. Use only when the user requests delivery: it sends to a real person's chat and cannot be taken back. Media rejection automatically falls back to a file once when possible. Check outcome and delivered_as; accepted only means the platform took the message, not that anyone read it. Never retry when the outcome is unknown — the first attempt may have gone through, and a retry would send it twice — and do not repeat a successful file fallback. Recipients are determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "path": {
          "type": "string",
          "description": "Absolute path of an existing local file, after writing is complete."
        },
        "file_name": {
          "type": "string",
          "description": "Optional name to show the recipient instead of the file's own name."
        },
        "duration_ms": {
          "type": "integer",
          "minimum": 0,
          "description": "Optional video length in milliseconds, when known."
        },
        "thumbnail_path": {
          "type": "string",
          "description": "Optional absolute path of an existing local image to use as the video cover."
        }
      },
      "required": [
        "path"
      ]
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": true,
      "idempotentHint": false,
      "openWorldHint": true
    }
  },
  {
    "name": "send_file",
    "description": "Send an existing local file, including audio, to this terminal's bound mobile chat as a file attachment. Use only when the user requests delivery: it sends to a real person's chat and cannot be taken back. Media rejection automatically falls back to a file once when possible. Check outcome and delivered_as; accepted only means the platform took the message, not that anyone read it. Never retry when the outcome is unknown — the first attempt may have gone through, and a retry would send it twice — and do not repeat a successful file fallback. Recipients are determined by the plugin, not arguments.",
    "inputSchema": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "path": {
          "type": "string",
          "description": "Absolute path of an existing local file, after writing is complete."
        },
        "file_name": {
          "type": "string",
          "description": "Optional name to show the recipient instead of the file's own name."
        }
      },
      "required": [
        "path"
      ]
    },
    "annotations": {
      "readOnlyHint": false,
      "destructiveHint": true,
      "idempotentHint": false,
      "openWorldHint": true
    }
  }
]
````

