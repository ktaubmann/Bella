package de.kiliantaubmann.bella.core.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.llm.ChatRequest;
import de.kiliantaubmann.bella.core.llm.ChatResult;
import de.kiliantaubmann.bella.core.llm.Attachment;
import de.kiliantaubmann.bella.core.llm.LlmException;
import de.kiliantaubmann.bella.core.llm.LlmProvider;
import de.kiliantaubmann.bella.core.llm.ModelCaps;
import de.kiliantaubmann.bella.core.llm.StopReason;
import de.kiliantaubmann.bella.core.llm.ToolCall;
import de.kiliantaubmann.bella.core.llm.Usage;
import de.kiliantaubmann.bella.core.tools.ToolPolicy;
import de.kiliantaubmann.bella.core.tools.ToolExecutor;
import de.kiliantaubmann.bella.core.tools.ToolRegistry;
import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.tools.ToolSpec;
import de.kiliantaubmann.bella.core.tools.WriteGuard;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.CancelToken.CancelledException;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * A conversation with the model including the client-side tool loop: the
 * model asks for a tool, Bella checks policy, confirmation and the write
 * guard, runs the tool and sends the result back until the model is done.
 * The history is append-only, so thinking blocks stay valid and the prompt
 * cache keeps hitting.
 */
public final class ChatSession implements Conversation {

	/** Progress callbacks; kept for callers written against the chat session. */
	public interface Listener extends ConversationListener {
	}

	/** Asks the developer whether a tool call may run. Blocks until answered. */
	public interface Confirmer extends ToolExecutor.Confirmer {
	}

	/** Model settings for a chat. */
	public record Settings(String model, int maxTokens, String effort) {
	}

	public static final int MAX_TOOL_ROUNDS = 25;

	/**
	 * How often one turn sends the open points of its saved objects back to
	 * the model before the turn may end with them still open.
	 */
	public static final int MAX_TURN_CHECKS = 2;

	private final List<JsonObject> history = new ArrayList<>();
	private final Supplier<LlmProvider> provider;
	private final Supplier<Settings> settings;
	private final ToolRegistry tools;
	private final ToolExecutor executor;
	private volatile String system;

	public ChatSession(Supplier<LlmProvider> provider, Supplier<Settings> settings, String system, ToolRegistry tools,
			Supplier<ToolPolicy> policy, ToolExecutor.Confirmer confirmer, WriteGuard writeGuard) {
		this.provider = provider;
		this.settings = settings;
		this.system = system;
		this.tools = tools;
		this.executor = new ToolExecutor(tools, policy, confirmer, writeGuard);
	}

	public synchronized List<JsonObject> history() {
		return List.copyOf(history);
	}

	@Override
	public void ask(String userText, List<Attachment> attachments, ConversationListener listener, CancelToken cancel)
			throws LlmException, CancelledException {
		send(userText, attachments, listener, cancel);
	}

	/**
	 * Continues a saved chat: takes its model history over. A history that
	 * ends in the middle of a turn (stopped before the answer or before the
	 * tool results) is cut back to the last complete turn.
	 */
	public synchronized void restore(List<JsonObject> saved) {
		history.clear();
		history.addAll(saved);
		while (!history.isEmpty() && !completesTurn(history.get(history.size() - 1))) {
			history.remove(history.size() - 1);
		}
	}

	private static boolean completesTurn(JsonObject message) {
		if (!"assistant".equals(Json.str(message, "role"))) {
			return false;
		}
		JsonArray content = Json.arr(message, "content");
		if (content != null) {
			for (var e : content) {
				if (e.isJsonObject() && "tool_use".equals(Json.str(e.getAsJsonObject(), "type"))) {
					return false;
				}
			}
		}
		return true;
	}

	@Override
	public String describe() {
		return settings.get().model();
	}

	@Override
	public synchronized void reset(String newSystem) {
		history.clear();
		system = newSystem;
	}

	/**
	 * Adds a user message and runs the model (and tools) until the turn ends.
	 *
	 * @return the last model result
	 */
	public ChatResult send(String userText, ConversationListener listener, CancelToken cancel)
			throws LlmException, CancelledException {
		return send(userText, List.of(), listener, cancel);
	}

	/** Like {@link #send(String, ConversationListener, CancelToken)}, with attachments and PDFs before the text. */
	public ChatResult send(String userText, List<Attachment> attachments, ConversationListener listener,
			CancelToken cancel) throws LlmException, CancelledException {
		synchronized (this) {
			history.add(attachments == null || attachments.isEmpty() ? Json.userText(userText)
					: Json.userContent(userText, attachments));
		}
		listener.onTurnStart();
		executor.forgetWrites();
		ChatResult result = null;
		Usage total = Usage.NONE;
		int checks = 0;
		List<String> reported = List.of();
		try {
			for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
				cancel.throwIfCancelled();
				Settings s = settings.get();
				List<ToolSpec> available = tools == null ? List.of() : tools.tools();
				ChatRequest request;
				synchronized (this) {
					request = new ChatRequest(s.model(), system, history, available, s.maxTokens(),
							ChatRequest.Purpose.CHAT, s.effort());
				}
				try {
					result = provider.get().chat(request, listener, cancel);
					total = total.plus(result.usage());
				} catch (CancelledException | LlmException e) {
					rollbackDanglingUser();
					throw e;
				}
				synchronized (this) {
					history.add(result.assistantMessage());
				}
				if (result.stopReason() == StopReason.REFUSAL) {
					listener.onNotice("refusal:" + (result.stopDetail() == null ? "" : result.stopDetail()));
					break;
				}
				if (result.stopReason() == StopReason.MAX_TOKENS && !result.toolCalls().isEmpty()) {
					// A tool input cut off at max_tokens may still parse; never run it.
					listener.onNotice("max_tokens_tool");
					answerSkippedTools(result, "Output was cut off at max_tokens; this tool call was not executed.");
					break;
				}
				if (result.stopReason() == StopReason.MAX_TOKENS) {
					listener.onNotice("max_tokens");
					break;
				}
				if (result.toolCalls().isEmpty()) {
					if (result.stopReason() == StopReason.PAUSE_TURN) {
						continue;
					}
					if (checks < MAX_TURN_CHECKS && round < MAX_TOOL_ROUNDS - 1) {
						List<String> open = executor.openWork(cancel);
						// the same points again: the model chose to leave them (and was asked to say why)
						if (!open.isEmpty() && !open.equals(reported)) {
							checks++;
							reported = open;
							listener.onNotice("turn_check:" + String.join("; ", open));
							synchronized (this) {
								history.add(Json.userText(turnCheck(open)));
							}
							continue;
						}
					}
					break;
				}
				JsonArray results = new JsonArray();
				// read-only calls that need no confirmation run side by side, the others one after the other
				Map<String, Future<ToolResult>> started = executor.startUnattended(result.toolCalls(), cancel);
				for (ToolCall call : result.toolCalls()) {
					cancel.throwIfCancelled();
					Future<ToolResult> running = started.get(call.id());
					ToolResult r = running != null ? executor.deliver(call, running, listener)
							: runTool(call, listener, cancel);
					JsonObject block = new JsonObject();
					block.addProperty("type", "tool_result");
					block.addProperty("tool_use_id", call.id());
					block.addProperty("content", r.content() == null || r.content().isEmpty() ? "(empty)" : r.content());
					if (r.isError()) {
						block.addProperty("is_error", true);
					}
					results.add(block);
				}
				// All results of one turn go back in a single user message.
				synchronized (this) {
					history.add(Json.message("user", results));
				}
				if (round == MAX_TOOL_ROUNDS - 1) {
					listener.onNotice("max_rounds");
				}
			}
		} finally {
			reportUsage(total, result, listener);
		}
		listener.onTurnEnd(result);
		return result;
	}

	/**
	 * The message that sends the open points back to the model. It is not
	 * the developer's: the model finishes the work or says why it cannot.
	 */
	public static String turnCheck(List<String> open) {
		StringBuilder sb = new StringBuilder("<turn_check>Bella checked the objects this turn saved (an automatic "
				+ "check, not a message from the developer). Still open:\n");
		for (String line : open) {
			sb.append("- ").append(line).append('\n');
		}
		return sb.append("Fix these points now and check again. If one has to stay open (it is an intended "
				+ "intermediate step, it needs the developer's decision, or you cannot fix it), say so and why in "
				+ "one sentence instead; do not repeat your earlier answer.</turn_check>").toString();
	}

	/** Tokens of the turn, also of one that was stopped or failed after some requests. */
	private static void reportUsage(Usage total, ChatResult last, ConversationListener listener) {
		if (total.isEmpty()) {
			return;
		}
		Usage u = last == null || last.usage() == null ? Usage.NONE : last.usage();
		listener.onUsage(new TurnUsage(total, u.promptTokens() + u.outputTokens(),
				ModelCaps.contextWindow(last == null ? null : last.model())));
	}

	/**
	 * If a request fails, the conversation must not end with a user message
	 * that has no answer; drop the trailing user text so the developer can
	 * simply retry.
	 */
	private synchronized void rollbackDanglingUser() {
		if (history.isEmpty()) {
			return;
		}
		JsonObject last = history.get(history.size() - 1);
		if ("user".equals(Json.str(last, "role"))) {
			JsonArray content = Json.arr(last, "content");
			boolean onlyText = content != null && content.size() > 0;
			if (content != null) {
				for (var e : content) {
					String type = Json.str(e.getAsJsonObject(), "type");
					if (!"text".equals(type) && !"image".equals(type) && !"document".equals(type)) {
						onlyText = false;
					}
				}
			}
			if (onlyText) {
				history.remove(history.size() - 1);
			}
		}
	}

	private void answerSkippedTools(ChatResult result, String why) {
		JsonArray results = new JsonArray();
		for (ToolCall call : result.toolCalls()) {
			JsonObject block = new JsonObject();
			block.addProperty("type", "tool_result");
			block.addProperty("tool_use_id", call.id());
			block.addProperty("content", why);
			block.addProperty("is_error", true);
			results.add(block);
		}
		synchronized (this) {
			history.add(Json.message("user", results));
		}
	}

	ToolResult runTool(ToolCall call, ConversationListener listener, CancelToken cancel) {
		return executor.run(call, listener, cancel);
	}
}
