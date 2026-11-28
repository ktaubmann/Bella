package de.kiliantaubmann.bella.ui.editor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.eclipse.jface.text.IDocument;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IEditorReference;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

import com.google.gson.JsonObject;

import de.kiliantaubmann.bella.core.abap.AbapEdit;
import de.kiliantaubmann.bella.core.abap.AbapSlices;
import de.kiliantaubmann.bella.core.abap.ClassSurgery;
import de.kiliantaubmann.bella.core.abap.CodeEdits;
import de.kiliantaubmann.bella.core.abap.ObjectTarget;
import de.kiliantaubmann.bella.core.adt.AdtBackend;
import de.kiliantaubmann.bella.core.adt.AdtClient;
import de.kiliantaubmann.bella.core.adt.AdtEditorObject;
import de.kiliantaubmann.bella.core.adt.AdtSystemInfo;
import de.kiliantaubmann.bella.core.adt.AdtTextSymbols;
import de.kiliantaubmann.bella.core.conventions.NamingRules;
import de.kiliantaubmann.bella.core.lint.AbapLint;
import de.kiliantaubmann.bella.core.tools.ToolRegistry;
import de.kiliantaubmann.bella.core.tools.ToolResult;
import de.kiliantaubmann.bella.core.tools.ToolSpec;
import de.kiliantaubmann.bella.core.tools.WriteGuard;
import de.kiliantaubmann.bella.core.util.Json;
import de.kiliantaubmann.bella.core.util.Log;
import de.kiliantaubmann.bella.ui.BellaPlugin;
import de.kiliantaubmann.bella.ui.Messages;

/**
 * Redirects source writes aimed at an object that is open in an editor into
 * that editor. The object is locked by the editor anyway; the developer
 * reviews the change there and saves and activates it in ADT.
 */
public final class OpenEditorRouter implements WriteGuard {

	/** A source write or code edit whose object is open in an editor. */
	@Override
	public boolean writesIntoEditor(ToolSpec tool, JsonObject input) {
		if (!"adt_edit_code".equals(tool.name()) && !ObjectTarget.isSourceWrite(tool, input)) {
			return false;
		}
		Optional<ObjectTarget> target = ObjectTarget.fromToolInput(input);
		if (target.isEmpty()) {
			return false;
		}
		AtomicReference<Boolean> open = new AtomicReference<>(false);
		Display.getDefault().syncExec(() -> open.set(findOpenEditor(target.get()) != null));
		return open.get();
	}

	@Override
	public Optional<ToolResult> intercept(ToolSpec tool, JsonObject input) {
		List<ObjectTarget> activated = ObjectTarget.activationTargets(tool, input);
		if (!activated.isEmpty()) {
			AtomicReference<Optional<ToolResult>> result = new AtomicReference<>(Optional.empty());
			Display.getDefault().syncExec(() -> result.set(unsavedBeforeActivation(activated)));
			return result.get();
		}
		if (ToolRegistry.ADT_PROVIDER_ID.equals(tool.providerId())
				&& "adt_write_text_elements".equals(tool.remoteName())) {
			Optional<ObjectTarget> target = ObjectTarget.fromToolInput(input);
			if (target.isEmpty()) {
				return Optional.empty();
			}
			AtomicReference<Optional<ToolResult>> result = new AtomicReference<>(Optional.empty());
			Display.getDefault().syncExec(() -> result.set(unsavedBeforeTextElements(target.get())));
			return result.get();
		}
		if ("adt_edit_code".equals(tool.name())) {
			Optional<ObjectTarget> target = ObjectTarget.fromToolInput(input);
			if (target.isEmpty()) {
				return Optional.empty();
			}
			AtomicReference<Optional<ToolResult>> result = new AtomicReference<>(Optional.empty());
			Display.getDefault().syncExec(() -> result.set(editInOpenEditor(target.get(), input)));
			return result.get();
		}
		if (!ObjectTarget.isSourceWrite(tool, input)) {
			return Optional.empty();
		}
		Optional<ObjectTarget> target = ObjectTarget.fromToolInput(input);
		if (target.isEmpty()) {
			return Optional.empty();
		}
		String source = ObjectTarget.sourceFromToolInput(input);
		String include = Json.str(input, "include");
		String method = Json.str(input, "method");
		String[] replace = input.has("old_text") ? new String[] { Json.str(input, "old_text"), Json.str(input, "new_text") }
				: null;
		AtomicReference<Optional<ToolResult>> result = new AtomicReference<>(Optional.empty());
		Display.getDefault().syncExec(() -> result.set(writeIntoOpenEditor(target.get(), include, method, source, replace)));
		return result.get();
	}

	/**
	 * @param replace with {@code old_text}: the exact text and its replacement,
	 *                applied to the editor buffer instead of a whole source
	 */
	private static Optional<ToolResult> writeIntoOpenEditor(ObjectTarget target, String include, String method,
			String source, String[] replace) {
		IEditorPart part = findOpenEditor(target);
		if (part == null) {
			return Optional.empty();
		}
		if (include != null && !include.isBlank() && !include.equalsIgnoreCase("main")) {
			return Optional.of(ToolResult.error(Messages.fmt("router.includeOpen", target.name())));
		}
		Optional<ITextEditor> editor = EditorBridge.textEditor(part);
		if (editor.isEmpty()) {
			return Optional.of(ToolResult.error(Messages.fmt("router.noTextEditor", target.name())));
		}
		IDocument doc = EditorBridge.document(editor.get());
		String before = doc.get();
		String written = source;
		if (replace != null) {
			if (source != null || method != null && !method.isBlank()) {
				return Optional.of(ToolResult.error(
						"Give either 'old_text' with 'new_text', or 'source' (optionally with 'method')."));
			}
			try {
				source = AbapEdit.replaceOnce(before, replace[0], replace[1]);
			} catch (AbapEdit.NoUniqueMatch e) {
				return Optional.of(ToolResult.error("Not changed in the open editor of " + target.name() + ": "
						+ e.getMessage()));
			}
		} else if (method != null && !method.isBlank()) {
			Optional<String> updated = AbapEdit.replaceMethod(before, method, source);
			if (updated.isEmpty()) {
				return Optional.of(ToolResult.error("Method " + method.toUpperCase(Locale.ROOT)
						+ " is not implemented in the open editor of " + target.name() + ". Implemented methods: "
						+ String.join(", ", AbapSlices.methodNames(before))));
			}
			source = updated.get();
		}
		String checked = replace != null ? source : written;
		return replaceBuffer(part, editor.get(), doc, target, before, source)
				.or(() -> Optional.of(ToolResult.ok(target.name()
						+ " is open in the developer's editor, so the new source was written into the editor buffer. "
						+ "It is NOT saved and NOT activated; the developer reviews it and saves/activates in ADT."
						+ styleCheck(checked, method != null && !method.isBlank(), lintTarget(part)))));
	}

	/** adt_edit_code on an open object: the same change, applied to the editor buffer. */
	private static Optional<ToolResult> editInOpenEditor(ObjectTarget target, JsonObject input) {
		IEditorPart part = findOpenEditor(target);
		if (part == null) {
			return Optional.empty();
		}
		Optional<ITextEditor> editor = EditorBridge.textEditor(part);
		if (editor.isEmpty()) {
			return Optional.of(ToolResult.error(Messages.fmt("router.noTextEditor", target.name())));
		}
		IDocument doc = EditorBridge.document(editor.get());
		String before = doc.get();
		String after;
		try {
			after = CodeEdits.apply(before, target.name(), input);
		} catch (ClassSurgery.SurgeryException e) {
			return Optional.of(ToolResult.error(e.getMessage()));
		}
		return replaceBuffer(part, editor.get(), doc, target, before, after)
				.or(() -> Optional.of(ToolResult.ok(target.name() + " is open in the developer's editor, so the change "
						+ "was made in the editor buffer. It is NOT saved and NOT activated; the developer reviews it and "
						+ "saves/activates in ADT.")));
	}

	/**
	 * Shows the diff preview and replaces the buffer; empty when the change
	 * went into the buffer, otherwise the result to report instead.
	 */
	private static Optional<ToolResult> replaceBuffer(IEditorPart part, ITextEditor editor, IDocument doc,
			ObjectTarget target, String before, String source) {
		if (before.equals(source)) {
			return Optional.of(ToolResult.ok("The open editor of " + target.name() + " already contains this source."));
		}
		part.getSite().getPage().activate(part);
		if (!DiffPreview.confirm(part.getSite().getShell(), Messages.fmt("diff.titleObject", target.name()), before,
				source)) {
			return Optional.of(ToolResult.error("The developer discarded the proposed change to " + target.name()
					+ " in the diff preview."));
		}
		try {
			EditorBridge.replace(editor, 0, doc.getLength(), source);
		} catch (Exception e) {
			return Optional.of(ToolResult.error("Could not write into the editor: " + e.getMessage()));
		}
		return Optional.empty();
	}

	/** Release of the editor's system if Bella knows it already; this runs on the UI thread, so it never asks SAP. */
	private static AbapLint.Target lintTarget(IEditorPart part) {
		try {
			return EditorBridge.adtObject(part).flatMap(o -> AdtSystemInfo.known(o.destinationId()))
					.map(AdtClient.SystemInfo::lintTarget).orElse(AbapLint.Target.UNKNOWN);
		} catch (RuntimeException | LinkageError e) {
			return AbapLint.Target.UNKNOWN;
		}
	}

	/** Bella's style check of the code written, as the ADT tools add it to a write in the SAP system. */
	private static String styleCheck(String written, boolean methodBody, AbapLint.Target target) {
		BellaPlugin plugin = BellaPlugin.getDefault();
		List<AbapLint.Finding> findings = AbapLint.check(written,
				plugin == null ? NamingRules.NONE : plugin.activeConventions().naming(), target);
		if (findings.isEmpty()) {
			return "";
		}
		return "\n\nBella's style check of the code written" + (methodBody ? " (line numbers count within the method body)" : "")
				+ "; fix the findings that apply:\n" + AbapLint.format(findings)
				+ AbapLint.fixHint(written, target, findings);
	}

	/**
	 * Activation works on the saved version. If an object is open with unsaved
	 * changes (e.g. code Bella just wrote into the editor), activating would
	 * activate and test the old code, so the call is stopped.
	 */
	private static Optional<ToolResult> unsavedBeforeActivation(List<ObjectTarget> targets) {
		List<String> unsaved = new ArrayList<>();
		for (ObjectTarget t : targets) {
			IEditorPart part = findOpenEditor(t);
			if (part != null && part.isDirty()) {
				unsaved.add(t.name());
			}
		}
		if (unsaved.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(ToolResult.error(String.join(", ", unsaved) + " is open in the developer's editor with "
				+ "unsaved changes; activating now would activate (and test) the last saved version. Not activated. "
				+ "Ask the developer to save (Ctrl+S) and activate (Ctrl+F3) in the editor."));
	}

	/**
	 * The text pool counts as part of its program, class or function group:
	 * written while one of their editors holds unsaved changes, ADT reports a
	 * version conflict on the next save. So the write waits until the
	 * developer saved. A function group's pool belongs to all its function
	 * modules and includes.
	 */
	private static Optional<ToolResult> unsavedBeforeTextElements(ObjectTarget target) {
		List<String> unsaved = new ArrayList<>();
		for (IEditorPart part : openEditors()) {
			if (!part.isDirty()) {
				continue;
			}
			Optional<AdtEditorObject> adt = EditorBridge.adtObject(part);
			Optional<AdtTextSymbols.Pool> pool = adt.flatMap(AdtTextSymbols::poolOf);
			boolean same = pool.isPresent()
					? pool.get().name().equalsIgnoreCase(target.name())
							&& (target.type() == null || pool.get().type().equalsIgnoreCase(target.type()))
					: target.matches(EditorBridge.objectName(part), adt.map(AdtEditorObject::type).orElse(null));
			if (same) {
				unsaved.add(EditorBridge.objectName(part));
			}
		}
		if (unsaved.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(ToolResult.error(String.join(", ", unsaved) + " (text pool of " + target.name()
				+ ") is open in the developer's editor with unsaved changes; writing the text elements now would make "
				+ "ADT report a version conflict when the developer saves. Not written. Ask the developer to save "
				+ "(Ctrl+S), then write the text elements again."));
	}

	/** The editors Eclipse has restored, in all windows and pages; UI thread. */
	private static List<IEditorPart> openEditors() {
		List<IEditorPart> out = new ArrayList<>();
		for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
			for (IWorkbenchPage page : window.getPages()) {
				for (IEditorReference ref : page.getEditorReferences()) {
					IEditorPart part = ref.getEditor(false);
					if (part != null) {
						out.add(part);
					}
				}
			}
		}
		return out;
	}

	/**
	 * An open editor showing the target object, searching all windows and
	 * pages. After a restart Eclipse restores an editor tab only when it is
	 * shown; such a tab counts as well and is restored when it matches.
	 */
	public static IEditorPart findOpenEditor(ObjectTarget target) {
		List<String> seen = new ArrayList<>();
		for (IWorkbenchWindow window : PlatformUI.getWorkbench().getWorkbenchWindows()) {
			for (IWorkbenchPage page : window.getPages()) {
				for (IEditorReference ref : page.getEditorReferences()) {
					IEditorPart part = ref.getEditor(false);
					if (part != null) {
						Optional<AdtEditorObject> adt = EditorBridge.adtObject(part);
						boolean matches = adt.isPresent() ? target.matches(adt.get().name(), adt.get().type())
								: target.matches(EditorBridge.objectName(part), null);
						if (matches) {
							return part;
						}
						seen.add(EditorBridge.objectName(part));
					} else if (matchesUnrestored(ref, target)) {
						IEditorPart restored = ref.getEditor(true);
						if (restored != null) {
							return restored;
						}
					} else {
						seen.add(ref.getTitle() + " (not restored)");
					}
				}
			}
		}
		Log.debug("router", () -> "no open editor for " + target.name() + "; open: " + seen);
		return null;
	}

	/** Whether a tab Eclipse has not restored yet shows the target: by its ADT input, else by its title. */
	private static boolean matchesUnrestored(IEditorReference ref, ObjectTarget target) {
		try {
			AdtBackend adt = BellaPlugin.getDefault().adt();
			if (adt != null) {
				Optional<AdtEditorObject> o = adt.editorObject(ref.getEditorInput());
				if (o.isPresent()) {
					return target.matches(o.get().name(), o.get().type());
				}
			}
		} catch (PartInitException | RuntimeException | LinkageError e) {
			// fall back to the title
		}
		return target.matches(EditorBridge.titleName(ref.getTitle()), null);
	}
}
