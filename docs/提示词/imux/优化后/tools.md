# imux 内置 MCP 工具说明

由 `PromptReviewDumpTest` 随测试生成，不要手改。以下是各服务向智能体公开的工具说明、输入参数和标记原文。

## imux_code

````text
[
  {
    "name": "find_references",
    "description": "Who uses a function, method, type, field, variable or constant: call it before changing one, and when reviewing or debugging code that uses it. It resolves each usage through the IDE's Find Usages index instead of matching text, and needs nothing installed on your side. Locate the symbol by `file` and 1-based `line` (its declaration or any use), plus `symbol` as written there or `column`; positions from search results or compiler errors work as-is. Returns each usage with its line and enclosing function or class, plus related `tests` (`tested_code` when the symbol is itself a test). Marks: `in_comment`, `in_test`, `access` (read or write), `via_alias` (renaming import), `references_via_overridden` (called through an interface or base method it implements), `implicit_usage` (a framework call the IDE recognizes; a missing mark proves nothing). `unanalyzed_mentions` are in files the IDE cannot analyze; check them yourself. Static resolution only: reflection, string-built names and generated code are missed, so an empty result does not mean unused. `unresolved`: the IDE lacks that library's SDK or dependency. `language_not_supported`: use your own tools. `overrides_incomplete`: check the type's interfaces yourself. No `in_test` mark does not prove production code.",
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
    "description": "Real calls up (`direction: callers`, default 3 levels) or down (`callees`, default 1): call it before changing a function or method, and when tracing how a behavior is reached. Unlike text search it follows interfaces, base methods and renaming imports; needs nothing installed on your side. Locate the symbol by `file` and 1-based `line` (its declaration or any use), plus `symbol` as written there or `column`; positions from search results or compiler errors work as-is. Each node carries file, line and column for a follow-up query. Marks: `via` (through an interface or base method; check which object is passed), `referenced_without_calling` (passed as a value, e.g. a callback; not walked), `implicit_usage` (called by a framework; the chain may end there yet be live). `unanalyzed_mentions`: callers in files the IDE cannot analyze; `not_expanded` and `unanalyzed_not_checked` nodes were cut off by time or size; re-query them if they matter. Static resolution only: reflection, string-built names and generated code are missed, so an empty result does not mean unused. `unresolved`: the IDE lacks that library's SDK or dependency. `language_not_supported`: use your own tools. `overrides_incomplete`: check the type's interfaces yourself. No `in_test` mark does not prove production code.",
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
    "description": "The whole inheritance, up (`direction: supers`: what it overrides, implements or extends) or down (`implementations`: what overrides, implements or extends it): call it before changing a method signature, an interface or a base class, and to find which implementation can actually run. A declaration names only its direct parents; this walks the rest through the IDE's index. Members that override or implement each other must change together. Locate the symbol by `file` and 1-based `line` (its declaration or any use), plus `symbol` as written there or `column`; positions from search results or compiler errors work as-is. Static resolution only: reflection, string-built names and generated code are missed, so an empty result does not mean unused. `unresolved`: the IDE lacks that library's SDK or dependency. `language_not_supported`: use your own tools. `overrides_incomplete`: check the type's interfaces yourself. No `in_test` mark does not prove production code.",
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
    "description": "A file's declarations as a tree: call it first on an unfamiliar or long file to decide what to read. It comes from the IDE's structure view, needs nothing installed on your side, and works while the IDE is still indexing (then without parents, marked `supers_skipped`). Each entry has its signature, kind, line, column and end line; types also list the parents they declare (`supers`). Pass an entry's `line`, `column` and plain name as `symbol` to `find_references`, `call_hierarchy` or `type_hierarchy`. It is an overview, not the code: read in full whatever you will change or draw a conclusion about. Inherited members and local variables are not listed; missing `supers` does not mean there are no parents. `language_not_supported` for files without a structure view.",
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
    "description": "Read this session's pair-programming state: whether it is on, the partner agent, whether a review is running, whether that review is one-time (one_time_review; enabled stays false during it), and which agent reviews once after this turn (scheduled_reviewer). The session is determined by the plugin, not arguments.",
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
    "description": "Turn on pair programming for this session, only when the user asks. After each turn a partner agent reviews the changes and sends feedback here; those messages open with a copilot-review header and are not user requests. The current turn is reviewed too. Omit agent for the default partner; switching partners cancels a running review. The session is determined by the plugin, not arguments.",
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
    "description": "Have a partner agent (the copilot) review this session's work once, when the user asks (e.g. \"review it with the copilot\"). The review starts when your current turn ends, so call it once and finish the task as usual. Its feedback arrives as a message with a copilot-review header: not a user request, so verify it, and the user's decisions win. It does not turn on continuous pair programming; if pairing is already on, this turn is reviewed anyway and the outcome is already_paired. Do not call it again while addressing that feedback (returns skipped_feedback_turn). If the user changes their mind, call disable_pair_programming to cancel the scheduled review. Omit agent for the default partner. The session is determined by the plugin, not arguments.",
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
    "description": "Show the user how this session's work is going: percent is your estimate (integer 0..100), message is what you are doing now. Call it directly when you start, on meaningful progress, when waiting begins or subagent results arrive, and with 100 when done; not on a timer, not after every tool call, not when nothing has changed. Only the main conversation reports; subagents must not. In message, mention waiting on subagents you depend on, not background services or copilot review. It is an estimate, not remaining time or a completion signal. The session is determined by the plugin, not arguments.",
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
    "description": "Turn off pair programming for this session and cancel a running review, including a one-time review scheduled with review_once that has not started yet (works even when pairing is off). Call only when the user explicitly asks; never to skip or end a review of your own work. The session is determined by the plugin, not arguments.",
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
    "description": "Read this session's read-aloud state: whether it is on (the IDE speaks replies through the computer's speakers), whether it is speaking now, whether the user stopped it by voice (stopped_for_user: the rest of this reply is skipped until their next message), and the last failure. The session is determined by the plugin, not arguments.",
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
    "description": "Turn on read-aloud for this session when the user asks (e.g. \"read it to me\", \"念给我听\"): the IDE speaks each new piece of your reply, skipping code blocks and tables. Only one session reads aloud at a time; this turns it off elsewhere. The session is determined by the plugin, not arguments.",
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
    "description": "Turn off read-aloud for this session and stop speaking now, when the user asks (e.g. \"stop reading\", \"别念了\"). The session is determined by the plugin, not arguments.",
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
    "description": "Read or change the computer-wide continuous-dictation preference, shared with Settings and session menus. Omit enabled to read it; true keeps listening after sending, false stops after the next dictated message is sent. Change it only when the user asks. It does not start or stop the microphone, change auto-send, or record phone audio; the value is a preference, not the microphone's state. The session is determined by the plugin, not arguments.",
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
    "description": "Read this terminal's mobile binding, connection and media limits; the binding can change at any time.",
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
    "description": "Send a local image to the bound mobile chat. Only when the user asks: it goes to a real person's chat and cannot be taken back. A rejected media type falls back to a file once on its own; check outcome and delivered_as. accepted means the platform took it, not that anyone read it. Never retry when the outcome is unknown: the first attempt may have gone through, and a retry would send it twice; after a successful file fallback, do not send it again. Recipients are set by the plugin, not arguments.",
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
    "description": "Send a local video to the bound mobile chat. DingTalk delivers it as a file, without duration or thumbnail; delivered_as says which. Only when the user asks: it goes to a real person's chat and cannot be taken back. A rejected media type falls back to a file once on its own; check outcome and delivered_as. accepted means the platform took it, not that anyone read it. Never retry when the outcome is unknown: the first attempt may have gone through, and a retry would send it twice; after a successful file fallback, do not send it again. Recipients are set by the plugin, not arguments.",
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
    "description": "Send a local file, including audio, to the bound mobile chat as an attachment. Only when the user asks: it goes to a real person's chat and cannot be taken back. A rejected media type falls back to a file once on its own; check outcome and delivered_as. accepted means the platform took it, not that anyone read it. Never retry when the outcome is unknown: the first attempt may have gone through, and a retry would send it twice; after a successful file fallback, do not send it again. Recipients are set by the plugin, not arguments.",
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

