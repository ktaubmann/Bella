package de.kiliantaubmann.bella.core.tools;

import java.util.Optional;

import com.google.gson.JsonObject;

/**
 * Hook that runs before a tool executes. The UI installs one that redirects
 * source writes aimed at an object that is open in an editor into that
 * editor's buffer instead of the SAP system.
 */
public interface WriteGuard {

	WriteGuard NONE = new WriteGuard() {
		@Override
		public Optional<ToolResult> intercept(ToolSpec tool, JsonObject input) {
			return Optional.empty();
		}

		@Override
		public boolean writesIntoEditor(ToolSpec tool, JsonObject input) {
			return false;
		}
	};

	/** @return a result to use instead of executing the tool, or empty to execute normally */
	Optional<ToolResult> intercept(ToolSpec tool, JsonObject input);

	/**
	 * Whether {@link #intercept} would write this call into an open editor,
	 * without doing it; for suggest mode, where nothing else may run. A guard
	 * that cannot tell answers {@code true}, so the call is not refused early.
	 */
	default boolean writesIntoEditor(ToolSpec tool, JsonObject input) {
		return true;
	}
}
