package de.kiliantaubmann.bella.core.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.llm.ToolCall;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.Json;
import de.kiliantaubmann.bella.core.util.Log;

/**
 * Runs a tool call the way Bella always does, no matter who asked for it
 * (Bella's own chat loop or the Claude Code CLI through Bella's MCP server):
 * validate input, apply the policy, let the write guard redirect writes to
 * open objects into the editor, ask for confirmation, then execute.
 */
public final class ToolExecutor {

	/** Asks the developer whether a tool call may run. Blocks until answered. */
	public interface Confirmer {
		boolean confirm(ToolSpec tool, JsonObject input);

		/**
		 * Like {@link #confirm(ToolSpec, JsonObject)}, but stops asking once
		 * {@code cancel} is cancelled, e.g. when the caller no longer waits.
		 */
		default boolean confirm(ToolSpec tool, JsonObject input, CancelToken cancel) {
			return confirm(tool, input);
		}
	}

	/**
	 * Thrown by a {@link Confirmer} that could not ask at all (no window to
	 * show the dialog in): the call does not run, and the caller is not told
	 * that the developer declined.
	 */
	public static final class ConfirmationUnavailable extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public ConfirmationUnavailable(String message) {
			super(message);
		}
	}

	/** Result of a call that was cancelled before it ran. */
	public static final String NOT_RUN = "Not run: the call was cancelled before it started (the caller stopped "
			+ "waiting, e.g. after a timeout). Nothing was changed.";

	/** Notified before and after a tool runs, e.g. to show it in the chat. */
	public interface Observer {

		Observer NONE = new Observer() {
		};

		default void onToolCall(ToolSpec tool, ToolCall call) {
		}

		default void onToolResult(ToolSpec tool, ToolCall call, ToolResult result) {
		}
	}

	private static final String AREA = "tool";
	/**
	 * Longest result handed to the model, in characters (about 15,000 tokens). Larger results (table
	 * contents, traces, very long sources) are cut: every result stays in the chat and is sent again with
	 * each later request, so one large read keeps costing tokens for the rest of the chat.
	 */
	static final int MAX_RESULT_CHARS = 60_000;
	/** Input of {@code adt_activate} that runs ABAP Unit after a successful activation. */
	static final String AUTO_TEST = "run_unit_tests";

	private final ToolRegistry tools;
	private final Supplier<ToolPolicy> policy;
	private final Confirmer confirmer;
	private final WriteGuard writeGuard;
	/** Successful write calls since {@link #forgetWrites()}, per provider id. */
	private final Map<String, List<ToolProvider.Write>> writes = new LinkedHashMap<>();

	public ToolExecutor(ToolRegistry tools, Supplier<ToolPolicy> policy, Confirmer confirmer, WriteGuard writeGuard) {
		this.tools = tools;
		this.policy = policy;
		this.confirmer = confirmer;
		this.writeGuard = writeGuard == null ? WriteGuard.NONE : writeGuard;
	}

	public ToolRegistry registry() {
		return tools;
	}

	/** At most this many tools of one turn run side by side; SAP serves one user's sessions in parallel. */
	static final int MAX_PARALLEL = 4;
	private static final ExecutorService PARALLEL = Executors.newVirtualThreadPerTaskExecutor();

	/**
	 * Starts the read-only calls of a turn that run without asking, so they run side by side; empty if fewer
	 * than two would. Each one's result is handed to the observer by {@link #deliver}, in the order of the
	 * calls, as if they had run one after the other.
	 */
	public Map<String, Future<ToolResult>> startUnattended(List<ToolCall> calls, CancelToken cancel) {
		List<ToolCall> unattended = calls.stream().filter(this::runsUnattended).limit(MAX_PARALLEL).toList();
		Map<String, Future<ToolResult>> started = new LinkedHashMap<>();
		if (unattended.size() < 2) {
			return started;
		}
		for (ToolCall call : unattended) {
			started.put(call.id(), PARALLEL.submit(() -> run(call, Observer.NONE, cancel)));
		}
		return started;
	}

	/** Reports a call started by {@link #startUnattended} to the observer and waits for its result. */
	public ToolResult deliver(ToolCall call, Future<ToolResult> running, Observer observer) {
		ToolSpec tool = tools.find(call.name()).orElseThrow();
		observer.onToolCall(tool, call);
		ToolResult result;
		try {
			result = running.get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			running.cancel(true);
			result = ToolResult.error("Interrupted.");
		} catch (ExecutionException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			result = ToolResult.error(cause.getMessage() == null ? cause.toString() : cause.getMessage());
		}
		observer.onToolResult(tool, call, result);
		return result;
	}

	/** Read-only, valid input and allowed without asking; never questions to the developer or the debugger. */
	boolean runsUnattended(ToolCall call) {
		if (tools == null || !call.inputValid()) {
			return false;
		}
		Optional<ToolSpec> spec = tools.find(call.name());
		if (spec.isEmpty()) {
			return false;
		}
		ToolSpec tool = spec.get();
		return tool.kind() == ToolSpec.Kind.READ && !ToolRegistry.ASK_PROVIDER_ID.equals(tool.providerId())
				&& !ToolRegistry.DEBUG_PROVIDER_ID.equals(tool.providerId())
				&& policy.get().decide(tool, call.input()) == ToolPolicy.Decision.AUTO;
	}

	public ToolResult run(ToolCall call, Observer observer, CancelToken cancel) {
		Optional<ToolSpec> spec = tools == null ? Optional.empty() : tools.find(call.name());
		if (spec.isEmpty()) {
			Log.warn(AREA, "unknown tool " + call.name());
			return ToolResult.error("Unknown tool: " + call.name());
		}
		ToolSpec tool = spec.get();
		observer.onToolCall(tool, call);
		long start = System.nanoTime();
		Log.debug(AREA, () -> tool.name() + " input: " + Log.clip(call.inputValid() ? Json.GSON.toJson(call.input())
				: call.rawInput()));
		ToolResult result;
		if (!call.inputValid()) {
			JsonObject err = new JsonObject();
			err.addProperty("INVALID_JSON", call.rawInput());
			err.addProperty("reason", call.inputError());
			result = ToolResult.error(Json.GSON.toJson(err));
			Log.warn(AREA, tool.name() + ": invalid input JSON: " + call.inputError());
		} else {
			result = decideAndRun(tool, call.input(), cancel);
		}
		result = limit(result);
		ToolResult r = result;
		String content = r.content() == null ? "" : r.content();
		if (r.isError()) {
			Log.warn(AREA, tool.name() + " -> error (" + Log.millisSince(start) + " ms): " + Log.clip(content, 500));
		} else {
			Log.info(AREA, tool.name() + " -> ok, " + content.length() + " chars (" + Log.millisSince(start) + " ms)");
		}
		Log.debug(AREA, () -> tool.name() + " result:\n" + Log.clip(content));
		observer.onToolResult(tool, call, result);
		return result;
	}

	/** Cuts a result longer than {@link #MAX_RESULT_CHARS} at a line end and says so. */
	static ToolResult limit(ToolResult result) {
		String content = result.content();
		if (content == null || content.length() <= MAX_RESULT_CHARS) {
			return result;
		}
		int cut = content.lastIndexOf('\n', MAX_RESULT_CHARS);
		if (cut < MAX_RESULT_CHARS / 2) {
			cut = MAX_RESULT_CHARS;
		}
		Log.info(AREA, "result cut from " + content.length() + " to " + cut + " chars");
		String note = "\n\n[Bella cut this result after " + cut + " of " + content.length() + " characters. It is "
				+ "incomplete: never write it back as a complete source. Ask for less instead, e.g. one 'method', "
				+ "'grep', fewer rows ('max_rows', 'where') or a narrower filter.]";
		return new ToolResult(content.substring(0, cut) + note, result.isError());
	}

	private ToolResult decideAndRun(ToolSpec tool, JsonObject input, CancelToken cancel) {
		ToolPolicy rules = policy.get();
		ToolPolicy.Decision decision = rules.decide(tool, input);
		Log.info(AREA, tool.name() + " (" + tool.providerId() + "): policy " + decision
				+ (rules.mode() == ChatMode.NORMAL ? "" : ", mode " + rules.mode()));
		if (decision == ToolPolicy.Decision.DENY) {
			return ToolResult.error(rules.refusal(tool));
		}
		// In the chat the write guard runs before confirmation: writing into an open editor is harmless
		// (nothing is saved) and the developer sees the diff there. For other programs every change asks
		// first, also one that only lands in an editor.
		boolean askFirst = rules.confirmsChanges() && decision == ToolPolicy.Decision.CONFIRM;
		Optional<ToolProvider> owner = tools.providerOf(tool.name());
		if (askFirst && rules.editorOnly(tool) && !writeGuard.writesIntoEditor(tool, input)) {
			// suggest mode would refuse the call after the developer said yes: refuse it without asking
			Log.info(AREA, tool.name() + ": refused in suggest mode");
			return ToolResult.error(rules.refusal(tool));
		}
		if (askFirst) {
			Optional<ToolResult> stop = refuseOrConfirm(owner, tool, input, decision, cancel);
			if (stop.isPresent()) {
				return stop.get();
			}
		}
		Optional<ToolResult> intercepted = writeGuard.intercept(tool, input);
		if (intercepted.isPresent()) {
			Log.info(AREA, tool.name() + ": redirected into the open editor");
			return intercepted.get();
		}
		if (rules.editorOnly(tool)) {
			Log.info(AREA, tool.name() + ": refused in suggest mode");
			return ToolResult.error(rules.refusal(tool));
		}
		if (!askFirst) {
			Optional<ToolResult> stop = refuseOrConfirm(owner, tool, input, decision, cancel);
			if (stop.isPresent()) {
				return stop.get();
			}
		}
		JsonObject effective = input;
		if (rules.mode() == ChatMode.AUTO && ToolRegistry.ADT_PROVIDER_ID.equals(tool.providerId())
				&& ("adt_activate".equals(tool.remoteName())
						|| "adt_create_object".equals(tool.remoteName()) && input.has("objects"))) {
			// Automode tests every activation, also the one at the end of a batch create; the model can
			// neither forget nor switch it off.
			effective = input.deepCopy();
			effective.addProperty(AUTO_TEST, true);
		}
		try {
			ToolResult result = owner.get().call(tool.remoteName(), effective, cancel);
			if (tool.kind() == ToolSpec.Kind.WRITE && result != null && !result.isError()) {
				synchronized (writes) {
					writes.computeIfAbsent(owner.get().id(), k -> new ArrayList<>())
							.add(new ToolProvider.Write(tool.remoteName(), effective.deepCopy()));
				}
			}
			return result;
		} catch (Exception e) {
			Log.error(AREA, tool.name() + " threw an exception", e);
			return ToolResult.error(e.getClass().getSimpleName() + ": " + e.getMessage());
		}
	}

	/** Starts a new turn: {@link #openWork} only looks at writes after this call. */
	public void forgetWrites() {
		synchronized (writes) {
			writes.clear();
		}
	}

	/**
	 * What is still open about the objects saved since {@link #forgetWrites()}
	 * (see {@link ToolProvider#openWork}). Activation is expected only in the
	 * modes that write without asking. A check that fails is logged and
	 * reports nothing: it must never break the chat.
	 */
	public List<String> openWork(CancelToken cancel) {
		Map<String, List<ToolProvider.Write>> copy;
		synchronized (writes) {
			if (writes.isEmpty()) {
				return List.of();
			}
			copy = new LinkedHashMap<>();
			writes.forEach((id, list) -> copy.put(id, List.copyOf(list)));
		}
		ChatMode mode = policy.get().mode();
		if (mode == ChatMode.PLAN || mode == ChatMode.SUGGEST) {
			return List.of();
		}
		List<String> open = new ArrayList<>();
		for (ToolProvider p : tools.providers()) {
			List<ToolProvider.Write> list = copy.get(p.id());
			if (list == null) {
				continue;
			}
			try {
				open.addAll(p.openWork(list, mode.writesWithoutAsking(), cancel));
			} catch (RuntimeException e) {
				Log.warn(AREA, "turn check of " + p.id() + " failed: " + e.getMessage());
			}
		}
		return open;
	}

	/** The provider's refusal or the developer's no, if any; empty when the call may run. */
	private Optional<ToolResult> refuseOrConfirm(Optional<ToolProvider> owner, ToolSpec tool, JsonObject input,
			ToolPolicy.Decision decision, CancelToken cancel) {
		if (owner.isEmpty()) {
			return Optional.of(ToolResult.error("Tool provider is no longer available: " + tool.name()));
		}
		Optional<String> refused = owner.get().refuse(tool.remoteName(), input, cancel);
		if (refused.isPresent()) {
			Log.info(AREA, tool.name() + ": refused by the provider: " + refused.get());
			return Optional.of(ToolResult.error(refused.get()));
		}
		boolean confirmed;
		try {
			confirmed = decision != ToolPolicy.Decision.CONFIRM || confirmer.confirm(tool, input, cancel);
		} catch (ConfirmationUnavailable e) {
			Log.warn(AREA, tool.name() + ": could not ask the developer: " + e.getMessage());
			return Optional.of(ToolResult.error("Not run: Bella could not ask the developer for confirmation ("
					+ e.getMessage() + "). The developer did not decline; nothing was changed. Ask them to bring "
					+ "Eclipse to the front and try again."));
		}
		if (cancel.isCancelled()) {
			// an answer given after the caller stopped waiting must not change anything: nobody gets the result
			Log.warn(AREA, tool.name() + ": cancelled before it ran");
			return Optional.of(ToolResult.error(NOT_RUN));
		}
		if (!confirmed) {
			Log.info(AREA, tool.name() + ": declined by the developer");
			return Optional.of(ToolResult.error("The developer declined this tool call."));
		}
		return Optional.empty();
	}
}
