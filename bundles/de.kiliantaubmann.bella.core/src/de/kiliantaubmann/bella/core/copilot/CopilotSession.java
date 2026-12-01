package de.kiliantaubmann.bella.core.copilot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.agent.ChatSession;
import de.kiliantaubmann.bella.core.agent.Conversation;
import de.kiliantaubmann.bella.core.agent.ConversationListener;
import de.kiliantaubmann.bella.core.llm.Attachment;
import de.kiliantaubmann.bella.core.llm.LlmException;
import de.kiliantaubmann.bella.core.mcp.McpServer;
import de.kiliantaubmann.bella.core.tools.ToolExecutor;
import de.kiliantaubmann.bella.core.util.CancelToken;
import de.kiliantaubmann.bella.core.util.CancelToken.CancelledException;
import de.kiliantaubmann.bella.core.util.Json;

/**
 * A chat through the GitHub Copilot CLI and therefore the developer's Copilot
 * subscription. One {@code copilot --acp} process lives as long as the chat
 * and keeps the history. The CLI calls Bella's tools through a private
 * {@link McpServer}, where the usual policy, open-editor router and
 * confirmation apply; everything else it asks permission for is rejected.
 */
public final class CopilotSession implements Conversation {

	static final long INTERRUPT_GRACE_MS = 3_000;

	private final CopilotCli cli;
	private final Supplier<ChatSession.Settings> settings;
	private final ToolExecutor executor;
	private final String version;

	private String system;
	private McpServer server;
	/** {@code --additional-mcp-config} of the running process; holds the MCP bearer token. */
	private Path mcpConfigFile;
	private Acp acp;
	private String sessionId;
	private String processModel;
	private String processEffort;
	/** The system prompt still has to be sent with the next message of this session. */
	private boolean sendSystem = true;
	/** The CLI lost the conversation and the developer was not told yet. */
	private boolean contextLost;
	private volatile Turn turn;
	private volatile ConversationListener turnListener;

	public CopilotSession(CopilotCli cli, Supplier<ChatSession.Settings> settings, String system,
			ToolExecutor executor, String version) {
		this.cli = cli;
		this.settings = settings;
		this.system = system;
		this.executor = executor;
		this.version = version;
	}

	@Override
	public synchronized boolean continuesConversation() {
		ChatSession.Settings s = settings.get();
		return acp != null && acp.isAlive() && !contextLost && Objects.equals(processModel, s.model())
				&& Objects.equals(processEffort, s.effort());
	}

	@Override
	public String describe() {
		String model = settings.get().model();
		return (model == null || model.isBlank() ? "default" : model) + " (Copilot)";
	}

	@Override
	public synchronized void reset(String newSystem) {
		stopProcess();
		system = newSystem;
		contextLost = false;
	}

	@Override
	public void ask(String userText, List<Attachment> attachments, ConversationListener listener, CancelToken cancel)
			throws LlmException, CancelledException {
		cancel.throwIfCancelled();
		listener.onTurnStart();
		// no turn check here yet; only keep the record of writes from growing over the chat
		executor.forgetWrites();
		Acp a;
		String sid;
		String prompt;
		Turn t = new Turn(listener);
		synchronized (this) {
			try {
				ensureSession();
			} catch (Acp.AcpException e) {
				stopProcess();
				listener.onNotice(Turn.notice(e));
				listener.onTurnEnd(null);
				return;
			}
			if (contextLost) {
				listener.onNotice("cp_restarted");
				contextLost = false;
			}
			a = acp;
			sid = sessionId;
			prompt = sendSystem && system != null && !system.isBlank()
					? "<instructions>\n" + system + "\n</instructions>\n\n" + userText
					: userText;
			sendSystem = false;
			turn = t;
			turnListener = listener;
		}
		server.setTurn(listener, cancel);
		cancel.onCancel(() -> interrupt(a, sid, t));
		List<Attachment> sent = new java.util.ArrayList<>();
		for (Attachment f : attachments == null ? List.<Attachment>of() : attachments) {
			if (f.isImage() ? a.imagePrompts() : a.resourcePrompts()) {
				sent.add(f);
			} else {
				listener.onNotice("cp_no_attachment:" + (f.name() == null ? f.mediaType() : f.name()));
			}
		}
		JsonObject result;
		try {
			result = a.request("session/prompt", promptParams(sid, prompt, sent), 0);
		} catch (Acp.AcpException e) {
			finish(t);
			if (cancel.isCancelled()) {
				throw new CancelledException();
			}
			listener.onNotice(Turn.notice(e));
			listener.onTurnEnd(t.result((String) null, processModel));
			return;
		} catch (IOException e) {
			finish(t);
			synchronized (this) {
				if (acp == a) {
					stopProcess();
				}
				contextLost = true;
			}
			if (cancel.isCancelled()) {
				throw new CancelledException();
			}
			throw new LlmException(0, e.getMessage());
		}
		finish(t);
		if (t.turnUsage(result) != null) {
			listener.onUsage(t.turnUsage(result));
		}
		String stop = Json.str(result, "stopReason");
		if (cancel.isCancelled() || "cancelled".equals(stop)) {
			listener.onTurnEnd(t.result(result, processModel));
			throw new CancelledException();
		}
		switch (String.valueOf(stop)) {
		case "max_tokens" -> listener.onNotice("max_tokens");
		case "max_turn_requests" -> listener.onNotice("max_rounds");
		case "refusal" -> listener.onNotice("refusal:");
		default -> {
		}
		}
		listener.onTurnEnd(t.result(result, processModel));
	}

	private void finish(Turn t) {
		t.finish();
		server.setTurn(null, null);
		turn = null;
		turnListener = null;
	}

	/**
	 * The ACP prompt. Leading {@code <instructions>} go into a second block:
	 * Copilot names the session after the first one, and the session list
	 * should show the question, not Bella's system prompt.
	 */
	static JsonObject promptParams(String sessionId, String text) {
		return promptParams(sessionId, text, List.of());
	}

	/**
	 * The ACP prompt with attachments after the question: images as {@code image} blocks, PDFs as embedded
	 * {@code resource} blocks.
	 */
	static JsonObject promptParams(String sessionId, String text, List<Attachment> attachments) {
		JsonArray prompt = new JsonArray();
		String end = "</instructions>";
		int close = text.startsWith("<instructions>") ? text.indexOf(end) : -1;
		String rest = close < 0 ? "" : text.substring(close + end.length()).strip();
		boolean split = close >= 0 && !rest.isEmpty();
		prompt.add(textBlock(split ? rest : text));
		// the attachments right after the question, which stays the first block
		for (Attachment file : attachments) {
			JsonObject block = new JsonObject();
			if (file.isImage()) {
				block.addProperty("type", "image");
				block.addProperty("mimeType", file.mediaType());
				block.addProperty("data", file.base64());
			} else {
				JsonObject resource = new JsonObject();
				resource.addProperty("uri", "file:///" + (file.name() == null ? "document.pdf" : file.name()));
				resource.addProperty("mimeType", file.mediaType());
				resource.addProperty("blob", file.base64());
				block.addProperty("type", "resource");
				block.add("resource", resource);
			}
			prompt.add(block);
		}
		if (split) {
			prompt.add(textBlock(text.substring(0, close + end.length())));
		}
		JsonObject p = new JsonObject();
		p.addProperty("sessionId", sessionId);
		p.add("prompt", prompt);
		return p;
	}

	private static JsonObject textBlock(String text) {
		JsonObject block = new JsonObject();
		block.addProperty("type", "text");
		block.addProperty("text", text);
		return block;
	}

	/** Asks the CLI to stop the turn; ends the process if it does not stop in time. */
	private void interrupt(Acp a, String sid, Turn t) {
		if (t.finished()) {
			return;
		}
		JsonObject p = new JsonObject();
		p.addProperty("sessionId", sid);
		try {
			a.notify("session/cancel", p);
		} catch (IOException e) {
			a.close();
			return;
		}
		Thread killer = new Thread(() -> {
			long deadline = System.currentTimeMillis() + INTERRUPT_GRACE_MS;
			while (!t.finished() && System.currentTimeMillis() < deadline) {
				try {
					Thread.sleep(50);
				} catch (InterruptedException e) {
					return;
				}
			}
			if (!t.finished()) {
				a.close();
			}
		}, "bella-copilot-interrupt");
		killer.setDaemon(true);
		killer.start();
	}

	private void onNotification(String method, JsonObject params) {
		Turn t = turn;
		if (t != null && "session/update".equals(method) && Objects.equals(Json.str(params, "sessionId"), sessionId)) {
			t.onUpdate(params);
		}
	}

	private JsonElement onRequest(String method, JsonObject params) throws Acp.AcpException {
		if ("session/request_permission".equals(method)) {
			return Turn.decidePermission(params, name -> executor.registry().find(name).isPresent(), title -> {
				ConversationListener l = turnListener;
				if (l != null) {
					l.onNotice("cp_denied:" + title);
				}
			});
		}
		throw new Acp.AcpException(-32601, "Not supported by Bella: " + method);
	}

	private void ensureSession() throws LlmException, Acp.AcpException {
		ChatSession.Settings s = settings.get();
		if (acp != null && (!acp.isAlive() || !Objects.equals(processModel, s.model())
				|| !Objects.equals(processEffort, s.effort()))) {
			stopProcess();
			contextLost = true;
		}
		if (acp != null) {
			return;
		}
		try {
			if (server == null) {
				server = new McpServer(executor, version);
			}
			server.start();
			Files.createDirectories(cli.workDir());
			// createTempFile is owner-only on POSIX; the file holds the MCP bearer token.
			mcpConfigFile = Files.createTempFile(cli.workDir(), "mcp-", ".json");
			Files.writeString(mcpConfigFile, Json.GSON.toJson(server.copilotConfig(CopilotCli.MCP_SERVER_NAME)),
					StandardCharsets.UTF_8);
		} catch (IOException e) {
			deleteConfig();
			throw new LlmException("Could not start Bella's tool server: " + e.getMessage(), e);
		}
		Acp a;
		try {
			a = cli.startAcp(s.model(), s.effort(), mcpConfigFile, this::onNotification, this::onRequest);
		} catch (LlmException e) {
			deleteConfig();
			throw e;
		}
		try {
			JsonObject created = a.request("session/new", cli.newSessionParams(), 60_000);
			sessionId = Json.str(created, "sessionId");
		} catch (IOException e) {
			a.close();
			deleteConfig();
			throw new LlmException("The Copilot CLI did not open a session: " + e.getMessage(), e);
		} catch (Acp.AcpException e) {
			a.close();
			deleteConfig();
			throw e;
		}
		acp = a;
		processModel = s.model();
		processEffort = s.effort();
		sendSystem = true;
	}

	private void stopProcess() {
		if (acp != null) {
			acp.close();
			acp = null;
		}
		sessionId = null;
		deleteConfig();
	}

	private void deleteConfig() {
		if (mcpConfigFile != null) {
			try {
				Files.deleteIfExists(mcpConfigFile);
			} catch (IOException e) {
				// a leftover temp file in Bella's work directory; the token dies with the server
			}
			mcpConfigFile = null;
		}
	}

	@Override
	public synchronized void close() {
		stopProcess();
		if (server != null) {
			server.close();
			server = null;
		}
	}
}
