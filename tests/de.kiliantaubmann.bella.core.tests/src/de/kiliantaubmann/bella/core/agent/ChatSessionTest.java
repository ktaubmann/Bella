package de.kiliantaubmann.bella.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.llm.ChatRequest;
import de.kiliantaubmann.bella.core.llm.ChatResult;
import de.kiliantaubmann.bella.core.llm.LlmProvider;
import de.kiliantaubmann.bella.core.llm.StopReason;
import de.kiliantaubmann.bella.core.llm.StreamListener;
import de.kiliantaubmann.bella.core.llm.ToolCall;
import de.kiliantaubmann.bella.core.llm.Usage;
import de.kiliantaubmann.bella.core.tools.Capability;
import de.kiliantaubmann.bella.core.tools.ChatMode;
import de.kiliantaubmann.bella.core.tools.ToolPolicy;
import de.kiliantaubmann.bella.core.tools.ToolProvider;
import de.kiliantaubmann.bella.core.tools.ToolRegistry;
import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.tools.ToolSpec;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;

class ChatSessionTest {

	/** Provider that replays scripted results and records requests. */
	static final class ScriptedLlm implements LlmProvider {
		final Deque<ChatResult> results = new ArrayDeque<>();
		final List<ChatRequest> requests = new ArrayList<>();

		@Override
		public String id() {
			return "fake";
		}

		@Override
		public ChatResult chat(ChatRequest request, StreamListener listener, CancelToken cancel) {
			requests.add(request);
			return results.poll();
		}
	}

	static ChatResult toolUse(StopReason stop, ToolCall... calls) {
		JsonArray content = new JsonArray();
		for (ToolCall c : calls) {
			JsonObject b = new JsonObject();
			b.addProperty("type", "tool_use");
			b.addProperty("id", c.id());
			b.addProperty("name", c.name());
			b.add("input", c.input());
			content.add(b);
		}
		return new ChatResult(Json.message("assistant", content), "", List.of(calls), stop, null, "m", Usage.NONE);
	}

	static ChatResult text(String t) {
		JsonArray content = new JsonArray();
		content.add(Json.textBlock(t));
		return new ChatResult(Json.message("assistant", content), t, List.of(), StopReason.END_TURN, null, "m",
				Usage.NONE);
	}

	static class Tools implements ToolProvider {
		final List<String> calls = new ArrayList<>();

		@Override
		public String id() {
			return "adt";
		}

		@Override
		public String displayName() {
			return "ADT";
		}

		@Override
		public List<ToolSpec> listTools() {
			JsonObject schema = Json.parseObject("{\"type\":\"object\"}");
			return List.of(ToolSpec.of("adt_read_source", "", schema, Capability.READ_SOURCE, ToolSpec.Kind.READ),
					ToolSpec.of("adt_write_source", "", schema, Capability.WRITE_SOURCE, ToolSpec.Kind.WRITE),
					ToolSpec.of("adt_transport_release", "", schema, null, ToolSpec.Kind.WRITE));
		}

		@Override
		public ToolResult call(String remoteName, JsonObject input, CancelToken cancel) {
			calls.add(remoteName);
			return ToolResult.ok("result of " + remoteName);
		}
	}

	private static ToolCall call(String id, String name) {
		return new ToolCall(id, name, Json.parseObject("{\"name\":\"ZCL_X\",\"source\":\"x\"}"), "{}", null);
	}

	private ChatSession session(ScriptedLlm llm, Tools tools, boolean confirm, List<String> confirmed,
			de.kiliantaubmann.bella.core.tools.WriteGuard guard) {
		ToolRegistry registry = new ToolRegistry();
		registry.addProvider(tools);
		registry.refresh(e -> {
		});
		return new ChatSession(() -> llm, () -> new ChatSession.Settings("m", 1000, null), "sys", registry,
				ToolPolicy::defaults, (tool, input) -> {
					confirmed.add(tool.name());
					return confirm;
				}, guard);
	}

	@Test
	void continuesASavedChatWithItsHistoryCutToTheLastCompleteTurn() throws Exception {
		Deque<ChatResult> script = new ArrayDeque<>(List.of(text("It reads orders."),
				toolUse(StopReason.TOOL_USE, call("t1", "adt_read_source"))));
		// stops the chat as soon as the model asks for a tool: the history ends with an unanswered tool_use
		LlmProvider stopping = new LlmProvider() {
			@Override
			public String id() {
				return "fake";
			}

			@Override
			public ChatResult chat(ChatRequest request, StreamListener listener, CancelToken cancel) {
				ChatResult r = script.poll();
				if (!r.toolCalls().isEmpty()) {
					cancel.cancel();
				}
				return r;
			}
		};
		ToolRegistry registry = new ToolRegistry();
		registry.addProvider(new Tools());
		registry.refresh(e -> {
		});
		ChatSession earlier = new ChatSession(() -> stopping, () -> new ChatSession.Settings("m", 1000, null), "sys",
				registry, ToolPolicy::defaults, (tool, input) -> true, null);
		earlier.send("explain", new ChatSession.Listener() {
		}, CancelToken.NONE);
		try {
			earlier.send("and now?", new ChatSession.Listener() {
			}, new CancelToken());
		} catch (CancelToken.CancelledException expected) {
			// expected
		}
		assertEquals(4, earlier.history().size());

		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(text("Sure."));
		ChatSession continued = session(llm, new Tools(), true, new ArrayList<>(), null);
		continued.restore(earlier.history());
		continued.send("go on", new ChatSession.Listener() {
		}, CancelToken.NONE);
		List<JsonObject> sent = llm.requests.get(0).messages();
		assertEquals(List.of("user", "assistant", "user"), sent.stream().map(m -> Json.str(m, "role")).toList());
		assertEquals("explain", Json.arr(sent.get(0), "content").get(0).getAsJsonObject().get("text").getAsString());
		assertEquals("go on", Json.arr(sent.get(2), "content").get(0).getAsJsonObject().get("text").getAsString());
	}

	@Test
	void usageSumsAllRequestsOfATurnAndMeasuresTheContextByTheLast() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		ChatResult tool = toolUse(StopReason.TOOL_USE, call("t1", "adt_read_source"));
		llm.results.add(new ChatResult(tool.assistantMessage(), "", tool.toolCalls(), StopReason.TOOL_USE, null,
				"claude-opus-5", new Usage(5000, 100, 0, 4000)));
		ChatResult answer = text("It reads orders.");
		llm.results.add(new ChatResult(answer.assistantMessage(), answer.text(), List.of(), StopReason.END_TURN, null,
				"claude-opus-5", new Usage(1200, 300, 9000, 0)));
		List<TurnUsage> seen = new ArrayList<>();
		session(llm, new Tools(), true, new ArrayList<>(), null).send("explain", new ChatSession.Listener() {
			@Override
			public void onUsage(TurnUsage usage) {
				seen.add(usage);
			}
		}, CancelToken.NONE);
		assertEquals(1, seen.size());
		assertEquals(new Usage(6200, 400, 9000, 4000), seen.get(0).total());
		assertEquals(10_500, seen.get(0).contextTokens());
		assertEquals(1_000_000, seen.get(0).contextWindow());
		assertEquals(1, seen.get(0).contextPercent());
	}

	@Test
	void noUsageWhenTheBackendReportsNone() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(text("ok"));
		List<TurnUsage> seen = new ArrayList<>();
		session(llm, new Tools(), true, new ArrayList<>(), null).send("x", new ChatSession.Listener() {
			@Override
			public void onUsage(TurnUsage usage) {
				seen.add(usage);
			}
		}, CancelToken.NONE);
		assertTrue(seen.isEmpty());
	}

	@Test
	void runsReadToolsAutomaticallyAndLoopsUntilDone() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_read_source")));
		llm.results.add(text("It reads orders."));
		Tools tools = new Tools();
		List<String> confirmed = new ArrayList<>();
		ChatResult r = session(llm, tools, true, confirmed, null).send("explain", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertEquals("It reads orders.", r.text());
		assertEquals(List.of("adt_read_source"), tools.calls);
		assertTrue(confirmed.isEmpty());
		List<JsonObject> second = llm.requests.get(1).messages();
		assertEquals(3, second.size());
		JsonObject result = second.get(2).getAsJsonArray("content").get(0).getAsJsonObject();
		assertEquals("tool_result", result.get("type").getAsString());
		assertEquals("t1", result.get("tool_use_id").getAsString());
	}

	@Test
	void writeNeedsConfirmationAndDeclineIsReported() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		llm.results.add(text("ok"));
		Tools tools = new Tools();
		List<String> confirmed = new ArrayList<>();
		ChatSession s = session(llm, tools, false, confirmed, null);
		s.send("change it", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertEquals(List.of("adt_write_source"), confirmed);
		assertTrue(tools.calls.isEmpty());
		JsonObject result = s.history().get(2).getAsJsonArray("content").get(0).getAsJsonObject();
		assertTrue(result.get("is_error").getAsBoolean());
	}

	@Test
	void writeGuardRedirectsBeforeConfirmation() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		llm.results.add(text("done"));
		Tools tools = new Tools();
		List<String> confirmed = new ArrayList<>();
		ChatSession s = session(llm, tools, true, confirmed,
				(tool, input) -> Optional.of(ToolResult.ok("written into editor")));
		s.send("change it", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertTrue(confirmed.isEmpty());
		assertTrue(tools.calls.isEmpty());
		assertEquals("written into editor", s.history().get(2).getAsJsonArray("content").get(0).getAsJsonObject()
				.get("content").getAsString());
	}

	@Test
	void deniedToolsNeverRun() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_transport_release")));
		llm.results.add(text("sorry"));
		Tools tools = new Tools();
		session(llm, tools, true, new ArrayList<>(), null).send("release", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertTrue(tools.calls.isEmpty());
	}

	@Test
	void toolCallsCutOffAtMaxTokensAreNotExecuted() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.MAX_TOKENS, call("t1", "adt_read_source")));
		Tools tools = new Tools();
		List<String> notices = new ArrayList<>();
		ChatSession s = session(llm, tools, true, new ArrayList<>(), null);
		s.send("x", new ChatSession.Listener() {
			@Override
			public void onNotice(String message) {
				notices.add(message);
			}
		}, CancelToken.NONE);
		assertTrue(tools.calls.isEmpty());
		assertEquals(List.of("max_tokens_tool"), notices);
		// the dangling tool_use is answered so the next turn is valid
		assertEquals("user", s.history().get(s.history().size() - 1).get("role").getAsString());
	}

	@Test
	void invalidToolInputIsReturnedAsError() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE,
				new ToolCall("t1", "adt_read_source", new JsonObject(), "{\"name\":", "invalid JSON")));
		llm.results.add(text("retrying"));
		Tools tools = new Tools();
		ChatSession s = session(llm, tools, true, new ArrayList<>(), null);
		s.send("x", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertTrue(tools.calls.isEmpty());
		String content = s.history().get(2).getAsJsonArray("content").get(0).getAsJsonObject().get("content")
				.getAsString();
		assertTrue(content.contains("INVALID_JSON"));
	}

	@Test
	void turnsModelRequestsAndToolCallsAreLogged() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_read_source")));
		llm.results.add(text("It reads orders."));
		ToolRegistry registry = new ToolRegistry();
		registry.addProvider(new Tools());
		registry.refresh(e -> {
		});
		ChatSession session = new ChatSession(() -> de.kiliantaubmann.bella.core.llm.LoggingProvider.wrap(llm),
				() -> new ChatSession.Settings("m", 1000, null), "sys", registry, ToolPolicy::defaults,
				(tool, input) -> true, null);
		Conversation c = LoggingConversation.wrap(session);
		assertTrue(c.unwrap() == session);
		try (de.kiliantaubmann.bella.core.testutil.LogRecorder log = de.kiliantaubmann.bella.core.testutil.LogRecorder
				.start(de.kiliantaubmann.bella.core.util.Log.Level.DEBUG)) {
			c.ask("explain ZCL_X", new ConversationListener() {
			}, CancelToken.NONE);
			String all = log.all();
			assertTrue(all.contains("INFO [chat] ChatSession question: 13 chars"), all);
			assertTrue(all.contains("DEBUG [chat] question:\nexplain ZCL_X"), all);
			assertTrue(all.contains("INFO [llm] fake request: model=m, purpose=CHAT, messages=1, tools=3"), all);
			assertTrue(all.contains("INFO [tool] adt_read_source (adt): policy AUTO"), all);
			assertTrue(all.contains("INFO [tool] adt_read_source -> ok, 25 chars"), all);
			assertTrue(all.contains("DEBUG [tool] adt_read_source input: {\"name\":\"ZCL_X\""), all);
			assertTrue(all.contains("INFO [llm] fake answer: stop=END_TURN"), all);
			assertTrue(all.contains("DEBUG [chat] answer:\nIt reads orders."), all);
			assertTrue(all.contains("INFO [chat] ChatSession answered"), all);
		}
		// switched off: nothing more is recorded
		de.kiliantaubmann.bella.core.testutil.LogRecorder after = new de.kiliantaubmann.bella.core.testutil.LogRecorder();
		llm.results.add(text("again"));
		c.ask("more", new ConversationListener() {
		}, CancelToken.NONE);
		assertTrue(after.lines.isEmpty());
	}

	/** Tools whose turn check reports scripted open points, one list per check. */
	static final class CheckedTools extends Tools {
		final Deque<List<String>> open = new ArrayDeque<>();
		final List<List<ToolProvider.Write>> checked = new ArrayList<>();
		final List<Boolean> activation = new ArrayList<>();

		@Override
		public List<String> openWork(List<ToolProvider.Write> writes, boolean activate, CancelToken cancel) {
			checked.add(writes);
			activation.add(activate);
			List<String> next = open.poll();
			return next == null ? List.of() : next;
		}
	}

	private static ChatSession checkedSession(ScriptedLlm llm, Tools tools, ChatMode mode,
			de.kiliantaubmann.bella.core.tools.WriteGuard guard) {
		ToolRegistry registry = new ToolRegistry();
		registry.addProvider(tools);
		registry.refresh(e -> {
		});
		return new ChatSession(() -> llm, () -> new ChatSession.Settings("m", 1000, null), "sys", registry,
				() -> ToolPolicy.defaults().withMode(mode), (tool, input) -> true, guard);
	}

	private static String lastUserText(ChatRequest request) {
		JsonObject last = request.messages().get(request.messages().size() - 1);
		return Json.arr(last, "content").get(0).getAsJsonObject().get("text").getAsString();
	}

	@Test
	void openPointsOfSavedObjectsGoBackToTheModelOnce() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		llm.results.add(text("Done."));
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t2", "adt_write_source")));
		llm.results.add(text("Fixed and activated."));
		CheckedTools tools = new CheckedTools();
		tools.open.add(List.of("ZCL_X: saved but not activated"));
		List<String> notices = new ArrayList<>();
		ChatResult r = checkedSession(llm, tools, ChatMode.ACTIVATE, null).send("change it",
				new ChatSession.Listener() {
					@Override
					public void onNotice(String message) {
						notices.add(message);
					}
				}, CancelToken.NONE);
		assertEquals("Fixed and activated.", r.text());
		assertEquals(4, llm.requests.size());
		String check = lastUserText(llm.requests.get(2));
		assertTrue(check.startsWith("<turn_check>"), check);
		assertTrue(check.contains("- ZCL_X: saved but not activated"), check);
		assertEquals(List.of("turn_check:ZCL_X: saved but not activated"), notices);
		// the second check sees both writes of the turn and finds nothing open
		assertEquals(2, tools.checked.size());
		assertEquals(2, tools.checked.get(1).size());
		assertEquals("adt_write_source", tools.checked.get(1).get(0).remoteName());
		assertEquals("ZCL_X", Json.str(tools.checked.get(1).get(0).input(), "name"));
		assertEquals(List.of(true, true), tools.activation);
	}

	@Test
	void theSameOpenPointsAgainEndTheTurn() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		llm.results.add(text("Done."));
		llm.results.add(text("The error is intended: the next step adds the method."));
		CheckedTools tools = new CheckedTools();
		tools.open.add(List.of("ZCL_X: 1 syntax error (Error line 3: X is unknown)"));
		tools.open.add(List.of("ZCL_X: 1 syntax error (Error line 3: X is unknown)"));
		ChatResult r = checkedSession(llm, tools, ChatMode.NORMAL, null).send("change it",
				new ChatSession.Listener() {
				}, CancelToken.NONE);
		assertEquals("The error is intended: the next step adds the method.", r.text());
		assertEquals(3, llm.requests.size());
		assertEquals(List.of(false, false), tools.activation);
	}

	@Test
	void atMostTwoChecksPerTurn() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		llm.results.add(text("a"));
		llm.results.add(text("b"));
		llm.results.add(text("c"));
		CheckedTools tools = new CheckedTools();
		tools.open.add(List.of("one"));
		tools.open.add(List.of("two"));
		tools.open.add(List.of("three"));
		ChatResult r = checkedSession(llm, tools, ChatMode.AUTO, null).send("change it",
				new ChatSession.Listener() {
				}, CancelToken.NONE);
		assertEquals("c", r.text());
		assertEquals(ChatSession.MAX_TURN_CHECKS, tools.checked.size());
	}

	@Test
	void noCheckWithoutWritesOrForWritesIntoTheEditor() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_read_source")));
		llm.results.add(text("It reads orders."));
		CheckedTools tools = new CheckedTools();
		tools.open.add(List.of("never"));
		checkedSession(llm, tools, ChatMode.AUTO, null).send("explain", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertTrue(tools.checked.isEmpty());

		ScriptedLlm editing = new ScriptedLlm();
		editing.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		editing.results.add(text("Written into your editor."));
		de.kiliantaubmann.bella.core.tools.WriteGuard intoEditor = new de.kiliantaubmann.bella.core.tools.WriteGuard() {
			@Override
			public Optional<ToolResult> intercept(ToolSpec tool, JsonObject input) {
				return Optional.of(ToolResult.ok("written into the editor"));
			}
		};
		checkedSession(editing, tools, ChatMode.AUTO, intoEditor).send("change it", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertTrue(tools.checked.isEmpty());
		assertEquals(2, editing.requests.size());
	}

	@Test
	void writesOfAnEarlierTurnAreNotCheckedAgain() throws Exception {
		ScriptedLlm llm = new ScriptedLlm();
		llm.results.add(toolUse(StopReason.TOOL_USE, call("t1", "adt_write_source")));
		llm.results.add(text("Saved."));
		llm.results.add(text("It reads orders."));
		CheckedTools tools = new CheckedTools();
		ChatSession s = checkedSession(llm, tools, ChatMode.NORMAL, null);
		s.send("change it", new ChatSession.Listener() {
		}, CancelToken.NONE);
		s.send("explain", new ChatSession.Listener() {
		}, CancelToken.NONE);
		assertEquals(1, tools.checked.size());
	}
}
