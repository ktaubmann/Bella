<p align="center"><img src="docs/bella-logo.png" width="96" alt="Bella"></p>

# Bella – AI assistant for ABAP in Eclipse

Bella brings Claude into the SAP ABAP Development Tools (ADT). You can use it with an API key, **with your Claude subscription**, **with your GitHub Copilot subscription**, or with another model through an OpenAI-compatible endpoint.

- Explain code: right-click → *What happens here?*
- Chat with the code in your editor as context
- Generate code, rework a selection or implement a method, written **into the editor only**
- Inline AI completion as ghost text

Bella reaches the SAP system through your existing ADT logon. ARC-1 or any other MCP server can be added, and Bella can in turn offer its SAP tools to Claude Code, the GitHub Copilot CLI, VS Code or Cursor on your computer. The user interface is available in 14 languages.

<p align="center"><img src="docs/screenshots/diff-preview.png" width="760" alt="Bella shows a diff preview before it writes generated code into the ABAP editor"></p>

## Features

| | Feature | Where |
|---|---|---|
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/explain.png"> | **What happens here?** Explains the selection or, without a selection, the method at the cursor | Right-click in the editor → Bella |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/generate.png"> | **Generate code here…** Writes code at the cursor position, using the real definitions of the tables, classes and function modules involved | Right-click → Bella |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/rewrite.png"> | **Rework selection…** Fix errors, modern syntax, ABAP Cloud, performance, comments | Right-click → Bella |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/method.png"> | **Implement method** Writes the body of the METHOD/FORM/FUNCTION at the cursor | Right-click → Bella |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/insert.png"> | **AI completion** as grey ghost text; Tab accepts, Esc dismisses | `Ctrl+↑` (macOS: `Cmd+Option+Enter`), or automatically while typing (not with the Claude subscription or GitHub Copilot) |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/atc.png"> | **Check with ATC and fix…** Runs ATC on the object, lists the findings; Bella fixes the ticked ones in the editor (diff preview, not saved), at most 20 per run; after the save ATC runs again and offers the rest. Findings of another include (e.g. the test classes) are greyed out | Right-click → Bella, toolbar |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/transport.png"> | **Review transport request…** Pick one of your requests (or enter a number); Bella reviews it in the chat: what it does, findings per object, security, syntax/ATC/ABAP Unit, completeness, verdict. Read only | Menu *Bella*, right-click → Bella |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/atc.png"> | **Review code** Checks the selection or the method at the cursor with abap_lint, syntax check and ATC and reports blocking points, performance and Clean ABAP issues, most important first (read only) | Right-click → Bella (chat) |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/refactor.png"> | **Suggest refactoring / unit test** | Right-click → Bella (chat) |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/bella.png"> | **Chat** with editor context, streaming and tool calls; insert code blocks, replace the selection or take them over as a method body |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/image.png"> | **Files in the chat**: paste a screenshot (an error message, a SAP GUI screen, a diagram) with `Ctrl+V`, drop files on the input or pick them with the attach button; up to 10 per message. Images (PNG, JPEG, GIF, WebP, BMP; larger ones are scaled down to 1568 px) and PDFs go to the model as they are; text files such as `.md`, `.txt`, `.abap`, `.json`, `.xml` or `.csv` go into the message (up to 200,000 characters each). Images and PDFs work with the API key and the Claude subscription; OpenAI-compatible endpoints and GitHub Copilot need a model or CLI that takes them, text files work everywhere | Chat input |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/copy.png"> | **Markdown export**: *Save as Markdown* below each answer saves it as a `.md` file; *Export chat as Markdown…* saves the whole chat with your messages, the attached files and the tools used | Chat, view menu (⋮) |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/tool.png"> | **SAP tools**: search, read (also DDIC tables, structures, data elements, domains, table types, function modules, message classes, classic DDIC views, lock objects, technical table settings, transactions, enhancement implementations, enhancement spots, knowledge transfer documents, authorization fields, feature toggles, BOR object types, business configuration objects and the newer CDS, RAP event and application objects), table contents, context of used objects, where-used, syntax check (also for unsaved code), ABAP Unit and ATC (for one object or a whole package), style check, write, create, activate, test OData and REST services | automatically in the chat |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/bella.png"> | **Chat modes** from *Diff mode only* to *Automode*, and **Planning Mode** with accept, change or cancel (see below) | Drop-down and button below the chat input |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/bella.png"> | **Questions with options**: when a decision is yours, Bella asks with a menu as Claude Code does; pick with the mouse, arrow keys or digits, or type your own answer | in the chat |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/tool.png"> | **SAP tools for other programs**: Claude Code in a terminal, the Copilot CLI, VS Code or Cursor use Bella's SAP tools through your ADT logon, with confirmation in Eclipse; Bella suggests the console command including the token (see [Bella's tools in other programs](#bellas-tools-in-other-programs-mcp)) | *Preferences → Bella → MCP for other programs* |
| <img src="bundles/de.kiliantaubmann.bella.ui/icons/history.png"> | **Chat history**: chats are saved; open an earlier one to read and continue it | *Chats ▾* below the chat input, toolbar of the chat view |

<p align="center"><img src="docs/screenshots/context-menu.png" width="560" alt="Right-click in the ABAP editor: submenu Bella with its actions"></p>

**Changing shortcuts:** *Preferences → General → Keys*, filter for "Bella". `Ctrl+↑` only applies in editors Bella is attached to and replaces "Scroll Line Up" there. Bella does not use `Ctrl+Alt+Space`, because the Claude desktop app takes it for its quick entry on Windows.

<table>
<tr>
<td width="50%"><img src="docs/screenshots/generate-dialog.png" alt="Dialog 'Generate code at the cursor' with suggestions"><br><sub><b>Generate code at the cursor.</b> Describe what you need or pick a suggestion.</sub></td>
<td width="50%"><img src="docs/screenshots/explain-findings.png" alt="Bella explains a report and lists side effects and suspicious points"><br><sub><b>What happens here?</b> The explanation also lists side effects and suspicious points, here a missing authority check.</sub></td>
</tr>
<tr>
<td colspan="2" align="center"><img src="docs/screenshots/atc-findings.png" width="560" alt="Dialog 'ATC check' with the findings of a report, sorted by priority, each with a tick box"><br><sub><b>Check with ATC and fix.</b> The findings, most important first; Bella fixes the ticked ones in the editor after the diff preview.</sub></td>
</tr>
</table>

### Chat modes

A drop-down below the chat input sets how freely Bella may act, from careful to free. It applies from the next tool call on, and every chat starts with *Ask before changes*.

| Mode | Reading | Table contents | Writing into an open editor | Saving, creating, activating in SAP |
|---|---|---|---|---|
| **Diff mode only (suggest)** | runs | asks | diff preview | refused |
| **Ask before changes** (default) | runs | asks | diff preview | asks |
| **Read data without asking** | runs | runs | diff preview | asks |
| **Write and activate** | runs | asks | diff preview | runs |
| **Automode** | runs | runs | diff preview | runs, plus ABAP Unit after each activation (`adt_activate` with `run_unit_tests`); Bella carries the task out and fixes errors, ATC priority 1 and 2 findings and failing tests |

- Choosing one of the two modes that write without asking asks once for confirmation.
- **Planning Mode** (button next to *Send*): Bella reads and analyses what you typed and answers with a numbered plan; nothing is changed, also not in the editor. Below the plan you then choose:
  - **Accept plan**: Bella carries the plan out in the mode chosen in the drop-down (e.g. asking before each change, or everything at once in *Automode*).
  - **Change plan**: you type what should be different; Bella answers with a revised plan and asks again.
  - **Cancel**: the plan is dropped and nothing happens.
- In every mode the allowed packages, your `DENY` rules and the ban on releasing transports stay, and objects open in an editor are only changed in the editor (you save and activate those).
- The modes work the same with an API key, the Claude subscription and GitHub Copilot.
- Use the modes that write without asking in development systems only.

### How Bella gets SAP context

A model that does not know your system guesses field names and signatures. Bella therefore reads them from the system through your ADT logon:

- **Editor actions** (*Generate code here…*, *Rework selection…*, *Implement method*) first collect the objects the code and your instruction mention: tables in `SELECT`, types after `TYPE`, classes before `=>` or after `NEW`, function modules in `CALL FUNCTION`, and names such as `MARA` in "select mara and show". Bella loads their definitions (at most 12 objects, 8 seconds), adds them to the request and lists them in the diff preview under *SAP definitions used*. You can switch this off under *Preferences → Bella → Editor*. It needs ADT and an ABAP editor of a logged-on system; the completion (`Ctrl+↑`) stays without it so that it stays fast.
- **In the chat** the model calls `adt_context` or `adt_read_source` itself. To save tokens, `adt_read_source` can return a single method (`method`) or only the matching lines (`grep`), and `adt_write_source` can replace a single method. Sources are cached and revalidated with SAP (ETag), and a note tells the model when an object has saved changes that are not activated yet. `adt_context` takes an object name, a piece of code or a list of names and returns in one call: the public section of classes, interfaces, table and structure fields, CDS views, function module signatures, data elements and table types.
- **Style check**: `abap_lint` checks code without SAP access for obsolete statements (`MOVE`, `CALL METHOD`, `CREATE OBJECT`, header lines, `FORM` …), `SELECT *`, `SELECT` in loops, `SELECT … ENDSELECT`, unchecked `SELECT SINGLE`, `CATCH cx_root`, empty `CATCH` blocks, break-points, aborting messages, texts the user sees as literals instead of text symbols, selection texts set in code (`%_p_name_%_app_%-text`), unused variables, unused local types and private methods, unreachable code, `sy-subrc` not checked after `READ TABLE`, `ASSIGN`, `AUTHORITY-CHECK` or `CALL FUNCTION` with `EXCEPTIONS`, database changes in loops, `DELETE … INDEX sy-tabix` inside a loop over the same table, `MANDT` in SQL, `INTO` before `WHERE` in strict SQL, `EXIT`/`CHECK` outside loops, `EXPORTING` where `RETURNING` fits, an empty `CATCH` of a down cast, commented-out code, repeated `ELSEIF` conditions, mismatched `BEGIN OF`/`END OF` names, deep nesting, conditions with more than three parts joined by `AND`/`OR` (to be split into named intermediate variables), long or complex methods, a missing `@` in strict Open SQL, `CALL TRANSACTION` without `WITH AUTHORITY-CHECK`, dynamic SQL and generated code (`EXEC SQL`, `INSERT REPORT`, `GENERATE SUBROUTINE POOL` …), RFC calls without `system_failure`/`communication_failure`, `DELETE`/`MODIFY` that could mean an internal or a database table, `IS ASSIGNED` in a loop without `UNASSIGN`, table index 0, `WHEN OTHERS` not last, `TRY` without `CATCH`, changed system fields, a `CATCH` that only raises again, empty blocks, an `IF` alone in `ELSE`, Yoda conditions, chained assignments, an `IF … IS NOT INITIAL` around a `LOOP`, macros, classic exceptions in method definitions, `RETURNING` mixed with `EXPORTING`, test classes without `RISK LEVEL`/`DURATION`, function modules with a successor (abaplint's list), `NOT x IS …`, `RECEIVING`, an omittable `EXPORTING`, an `IF` that only sets `abap_true`/`abap_false`, `ELSE` after branches that all return, several statements on one line, blanks before the period, empty lines inside a statement, long lines, trailing spaces, runs of blank lines and mixed keyword case (rules after ARC-1's abaplint presets and [rules.abaplint.org](https://rules.abaplint.org), compared with abaplint on abapGit's sources). It knows the target system: syntax the system's SAP_BASIS release does not have yet (inline declarations, constructor expressions and table expressions before 7.40, `RAISE EXCEPTION NEW` before 7.52, `FINAL( )` before 7.57) is an error, and on ABAP Cloud so are classic statements, lists, dynpros, obsolete statements and SQL without `@`. Where the release offers them it suggests modern forms: `xsdbool( )`, `line_exists( )`, `CORRESPONDING #( )` and `RAISE EXCEPTION NEW`. CDS data definitions get CDS rules: obsolete DDIC-based views (`DEFINE VIEW` without `ENTITY`) and association names without a leading underscore. Errors and warnings come first, style hints after them, so the model fixes what matters and does not rework working code for every hint. With `fix` it rewrites what has exactly one correct form itself (`MOVE`, `COMPUTE`, `ADD`/`SUBTRACT`/`MULTIPLY`/`DIVIDE` as `+=` from 7.54 on, `REFRESH`, `CALL METHOD`, `CREATE OBJECT`, `DESCRIBE TABLE … LINES`, `NOT x IS …` as `x IS NOT …`, `RECEIVING` as an assignment, an omittable `EXPORTING`, an `IF` that only sets a flag as `xsdbool( )` from 7.40 on, `ELSE` after branches that all return, one statement per line, blanks before the period, empty lines in a statement, trailing spaces) and returns the corrected code; keywords inside literals never match, and chained statements, statements with comments or pragmas, dynamic calls stay as they are, and `REFRESH` and `DESCRIBE TABLE` are only rewritten for tables declared in the same source without a header line. The diff preview shows its findings for generated code. It is a small rule set of Bella's own, not abaplint and no replacement for ATC.
- **Checks before and after writing, as with ARC-1**: before `adt_write_source` saves an ABAP main source, SAP's syntax check runs on the new source; a write that adds syntax errors is refused (unless `allow_errors` says the errors are an intended step). Unlike ARC-1's local abaplint parser, SAP's compiler knows the system's real DDIC. A clean change costs one check, whose result also stands in for the check after saving. `adt_write_source` and `adt_create_object` add the style check of the code written and a syntax check of the saved version to their result (for CDS views, access controls, metadata extensions, behavior and service definitions only the syntax check), so the model fixes them before activating; a single method written with `method` is checked as the body of a method, so its declarations count as local data. When the activation of a table or structure fails, Bella runs SAP's check of the inactive version and adds the errors the activation did not name, with line and column (SAP's activation only says that the nametab cannot be generated, e.g. for a component with a missing type), as ARC-1 does. A program include is checked and activated within its main program, as Eclipse does (SAP checks an include only there, and 7.50 activates one only with it, "Select a master program"); an include used by several main programs is not checked alone, and Bella says to check the program or function group that includes it (ARC-1 1.12). `adt_activate` with `run_atc` runs ATC on the activated objects in the same call, because ATC checks the active version; findings are listed by priority. *Write and activate* and *Automode* run ATC once when a change is complete (not on every activation), fix priority 1 and 2 and explain what they leave.
- **Check at the end of a turn**: before an answer ends a turn in which Bella saved objects to the SAP system, Bella asks SAP again: syntax errors of the saved ABAP sources and, in *Write and activate* and *Automode*, objects that are still not activated go back to the model, which fixes them or says why one stays open (e.g. an intended intermediate step). This happens at most twice per turn and stops when the same points come back; the chat shows a notice each time. Writes into an open editor, plan and suggest mode are not checked. Also in chats through Claude Code, where the open points go to the CLI as another message of the same conversation; not yet for GitHub Copilot.
- **Quick fixes and pretty printer**: `adt_quickfix` lists SAP's own quick fixes (Ctrl+1) for the line of a syntax or ATC finding and previews one as a diff, ready for `adt_write_source`; `adt_format` formats code with the system's pretty printer settings; `adt_format_settings` changes those settings for everybody and always asks first.
- **Replacing a piece of source**: `adt_write_source` with `old_text` and `new_text` instead of `source` replaces one exact piece of the current source (programs, includes, classes, tables and structures, CDS sources), as ARC-1's `edit_content` does, so a small change does not resend the whole source. The text must occur exactly once (else Bella names how often it occurs), its line breaks follow the source, and everything outside it stays byte for byte. Bella reads the source again under the lock and refuses to save if it changed since it was read. The result passes the same checks as a whole source; in an open editor the change goes into the buffer with a diff preview.
- **Targeted class and program changes**: `adt_edit_code` adds a method (with an empty implementation), changes a method's signature, moves it to another section (keeping its body and ABAP Doc), deletes it, replaces the class definition, or replaces or adds a `FORM`/`MODULE` — without rewriting the whole source. A change that would add syntax errors is refused, and one that would leave a method declared without implementation (or the reverse) too, as in ARC-1's class surgery. Open objects are changed in the editor with a diff preview.
- **Source code search**: `adt_search_objects` with `search_in` `source` searches the text of ABAP sources through ADT's text search (as ARC-1's `SAPSearch` does), optionally only in one package or object type, and returns the objects with their matching lines. It needs SAP_BASIS 7.51 or later and the authorization S_ADT_RES.
- **Object directory lookup**: `adt_search_objects` with `search_in` `tadir` looks up exact names (up to 20, separated by commas) both through ADT and in TADIR and names objects only one of them knows, e.g. a TADIR entry left behind by an aborted create (as ARC-1's `tadir_lookup` with source `both`). A name neither knows is reported as free, also while a development package is set. An entry with the deletion flag is a deleted object whose deletion waits for the release of its transport request, not a leftover to clean up.
- **Speed**: `adt_context` and the editor actions load up to three definitions at the same time. The tool lists of MCP servers such as ARC-1 are kept for five minutes instead of being fetched before every chat question; a server that does not answer is asked again after a minute, and its tools stay out of the chat meanwhile.
- **Parallel reads**: when the model asks for several read-only tools at once that need no confirmation (e.g. three sources), they run side by side, up to four; the chat shows them one after the other as before. Writes and tools that ask first run one at a time.
- **Size limit**: a tool result longer than 60,000 characters (about 15,000 tokens) is cut at a line end with a note to ask for less (one method, matching lines, fewer rows). Every result stays in the chat and goes with each later request, so one large read would keep costing tokens.
- **Navigation and object information**: `adt_navigate` finds the definition of the symbol at a position, its references, ADT's code completion and a class hierarchy; `adt_object_info` shows the release state of an SAP API (C0–C4, successor of a deprecated API), the version history and a version's source, and program variants. `adt_object_info 'diff'` shows a unified diff between two versions of a source: by default the active one and the saved changes that are not activated yet, or two numbers from the version history (as ARC-1's `SAPRead` diff). `adt_navigate 'impact'` lists what a CDS view reads, associates and composes (from its source) and what uses it, grouped into CDS views, behavior and service definitions, service bindings, access controls, metadata extensions and ABAP code, direct uses only unless `include_indirect`; `adt_navigate 'structure'` shows the includes of a table or structure, followed five levels deep, and its append structures (as ARC-1's `SAPContext impact` and `structure`). `adt_navigate 'extensions'` lists the appends that the enhancement relation of a table or structure names, also appends with only value helps or foreign keys, and the behavior definitions that extend a behavior definition: found through the where-used list and kept only if their source has an `extend behavior for` statement on an entity of the base (as ARC-1's extension discovery). It follows only links SAP advertises below the object itself and says when the where-used index may be incomplete. Class enhancements and source plug-ins are not read, because their services differ per release and can dump on 7.58.
- **Deleting**: `adt_delete_object` checks the where-used list first, refuses while other objects use the object unless told otherwise, and always asks.
- **Text elements**: `adt_text_elements` reads and `adt_write_text_elements` writes the text pool of a program, class or function group through ADT's textelements service, as ARC-1's `SAPWrite edit_text_symbols` does: text symbols (`TEXT-001`), selection texts of `PARAMETERS` and `SELECT-OPTIONS`, and list headings, in the body format ADT and ARC-1 use (one `@MaxLength` per symbol, symbols separated by blank lines, unpadded selection names). SAP keeps selection texts only for fields of the active program; those it does not keep are listed for the developer to maintain in SE38. Bella adds a missing `@MaxLength` to text symbols, reads the part back to check that SAP kept the texts, and activates the text pool; `adt_activate` takes an inactive text pool of the activated program, class or function group along (or activate it alone with type `REPT`).
- **Creating objects**: `adt_create_object` creates classes, interfaces, programs, includes, function groups and function modules (with processing type normal, RFC or update), message classes with their messages, data elements, domains (with fixed values), table types, tables, structures, CDS views, access controls, metadata extensions, behavior definitions, service definitions, service bindings, BAdI implementations, lock objects and knowledge transfer documents, as ARC-1's `SAPWrite create` does. `adt_write_metadata` changes data elements, domains, table types, lock objects, the technical settings of a table, the messages of a message class and the BAdI implementations of an enhancement implementation; it reads the object first and changes only the fields given. Objects that depend on each other (a domain and its data element, a table and its CDS view, a RAP stack) go together into `objects` of `adt_create_object`: up to 20, created in that order and activated together at the end, as ARC-1's `batch_create`; every entry passes the same checks before anything is created, and the first failure stops the rest.
- **BAdI implementations**: `adt_read_source` with type `ENHS` lists the BAdIs of an enhancement spot with their interfaces and filters; with type `ENHO` it shows the BAdI implementations of an enhancement implementation in the form `adt_write_metadata` takes back. `adt_create_object` with type `ENHO`, `enhancement_spot` and `badi_implementations` (name, BAdI, implementing class, optionally a filter such as `COUNTRY = 'DE' OR COUNTRY = 'AT'`, short text, active, default) creates an enhancement implementation as Eclipse does: first the empty enhancement implementation, then the implementations in a locked save, because SAP fails when they come with the create in a transportable package. Before anything is created, Bella checks the BAdIs and filter names against the spot and refuses customer implementations of SAP-internal spots. `adt_write_metadata` adds or changes implementations by name and deletes them with `remove_implementations`; what SAP stores beyond the given fields (a stored filter, the customizing lock, the example flag, the ABAP language version) stays. The implementing class goes first in the same `objects` call, so both are activated together. Source code plug-ins and enhancement spots themselves are not created. Document format and order follow ARC-1, where they were verified on 7.58, 8.16 and BTP; in Bella they were tested against a simulated backend only.
- **Lock objects and technical settings**: `adt_create_object` with type `ENQU` and `tables` (the primary table first, each with its lock mode E, S, X or none) creates a lock object; SAP derives the lock parameters from the keys. `adt_write_metadata` changes the lock modes, the RFC flag and the parameters; changing the tables needs the parameters, and an empty parameter list is refused, because SAP would then derive every parameter as not wanted and `ENQUEUE_` would lock the whole table. Type `TABL/DTT` reads and changes the technical settings of a table (data class, size category, logging, buffering, and the load unit P "page preferred" on an activated column-store table, which SAP applies when it creates the database table): Bella locks them, reads SAP's document in the same session (including another user's pending change) and replaces only the given fields. New settings are activated with the table; a settings activation that leaves them inactive is reported. Both need an ADT service that 7.50 lacks.
- **Knowledge transfer documents**: `adt_create_object` with type `SKTD` and `documents_type` (`DDLS`, `BDEF`, `SRVD`, `SRVB` or `DEVC`) creates the Markdown documentation of an object under its name; classes, interfaces and programs are refused, as SAP dumps on them (ABAP Doc documents them). `adt_write_source` writes the Markdown into the document SAP returns; when several nodes are documented, each part goes under its `## <node id>` heading, as `adt_read_source` shows them. KTDs need SAP_BASIS 7.55.
- **Newer object types**: CDS simple types and enumerations (`DRTY`), scalar functions (`DSFD`), dynamic and static caches (`DTDC`, `DTSC`), logical external schemas (`DESD`), CSN models (`CSNM`), RAP event bindings and objects (`EVTB`, `EVTO`), communication targets (`COTA`), launchpad app descriptor items (`UIAD`), application log objects (`APLO`, active on save) and application job catalogs and templates (`SAJC`, `SAJT`), SAP object types and node types (`RONT`, `NONT`; activate the object type before its root node type) and business configuration maintenance objects (`SMBC`) are read, created and written through ADT's common contract for them: metadata and AFF JSON or CDS source. Most come with SAP_BASIS 8.16; `DRTY`, `DSFD`, `DTDC`, `EVTB`, `APLO`, `SAJC` and `SAJT` also with 7.58. A missing type is reported as such. The AFF JSON of a maintenance object or an application log object is first checked against SAP's schema for it (types, fixed values, allowed values, lengths, unknown properties), because SAP drops what it does not accept without an error; a write that does not fit is refused with every problem named (as ARC-1 1.11).
- **API packages**: `adt_read_source` reads API packages (`SOD1`) with the assignments that point to them and API package assignments (`SOD2`) with their API object, kind (OData V2/V4, SOAP, event, RFC, SQL …) and details; `include` `ord` reads an assignment's ORD document and `specs` lists its resource definitions (OpenAPI, EDMX, WSDL, AsyncAPI, RFC signature), which `include` `openapi`, `edmx` … read, as Eclipse's "ORD Document" and "Resource Definition" buttons do. `adt_create_object` creates them, `adt_write_source` changes their writable fields (the read can be sent back as it is; read-only fields are skipped) in SAP's document read under the lock, and `adt_delete_object` deletes them through SAP's deletion framework, refusing one that SAP would delete together with a knowledge transfer document. A field SAP switched off for the API package is refused, because SAP would keep the old value. On premise only; ported from ARC-1 1.11 and tested against a simulated backend only.
- **Secondary indexes**: type `TABL/DTI` with the name `TABLE~ID` reads, creates and writes a secondary index of a transparent table (AFF JSON: `uniqueIndex`, `indexFields` …); it takes the package of its table. `adt_read_source` of a table with `include` `indexes` lists them. An index activation with warnings is reported as unconfirmed, because 7.58 marks a unique index on duplicate data active with only a warning; Bella converts no database tables. Needs 7.58 or later (as verified by ARC-1; 7.50 has no service for them).
- **Further reads**: authorization fields (`AUTH`: data element, domain, check table, organizational level), feature toggles (`FEATURE_TOGGLE`: state per client and user) and BOR object types (`SOBJ`: their methods from table SWOTLV, with `method` the source of the implementing program), as ARC-1 reads them.

Tables and structures are read as source on newer ABAP releases (7.52 and later). On older releases, and for data elements, domains, table types and message classes, Bella summarizes the object's ADT description.

- **Table contents**: `adt_table_contents` reads rows of a table or CDS view through ADT's data preview, like SE16 or the SQL console: `table` with optional `columns`, `where` and `max_rows` (default 100, at most 1000), or a complete ABAP SQL `SELECT` in `sql`. Only a single `SELECT` is sent, and SAP checks your authorization for the data. Because the rows go to the model provider, Bella asks before each read unless the chat mode is *Read data without asking* or *Automode*.
- **Long texts and application logs**: `adt_table_contents` with `action` `long_text` reads saved SAPscript long texts (SO10, READ_TEXT) from STXH/STXL through the data preview and decodes the stored lines itself, without RFC or helpers in the system: `mode` `discover` lists the texts of a text object by name prefix, `read` returns up to 25 exact texts with their ITF format column, `search` finds a phrase in them. Only classic ITF texts with SAP's default persistence are read; any other storage is reported, never shown as an empty text. With `action` `application_log` it reads one saved application log (SLG1) by its 20-digit number through SAP's own service `APL_LOG_MANAGEMENT_SRV`, in pages of up to 100 messages, optionally only messages of the `severities` given (e.g. `A,E`), with the total count of messages, detail level and context fields SAP sends. Both are business data and ask first, like table rows. Ported from ARC-1 (`SAPQuery` `long_text`, `application_log`).
- **System knowledge**: `adt_list_systems` shows each system's SAP_BASIS release or whether it is an ABAP Cloud system, and the editor actions tell the model the release. `adt_transports 'for_object'` asks SAP which transport request a change needs, `adt_transports 'history'` lists the requests an object was changed in (from its version history), and `adt_diagnose 'short_dumps'` lists and reads runtime errors (ST22).
- **Diagnostics**: `adt_diagnose` reads system messages, gateway errors, ABAP profiler traces (hit list, statements, database accesses; one line per entry with times, hits and the calling program and line, read from SAP's real document shape as ARC-1 1.12 does; Bella arms aggregated traces, which have no call sequence) and trace requests, the state and directory of the SQL trace (ST05), the authorization trace (STUSERTRACE; it contains user names and authorization values, so Bella asks first like for table contents) and the ATC check variants. `adt_trace_control` arms or cancels a profiler trace for the next run of a user and switches the SQL trace on or off; it always asks.
- **CDS, inactive objects, components**: `adt_diagnose 'cds_testcases'` lists SAP's suggested ABAP Unit test cases for a CDS view (CDS Test Double Framework, from SAP_BASIS 8.16), `'cds_sql'` the native SQL CREATE statements a CDS view generates, `'inactive_objects'` the developer's saved but not activated objects with their requests (`adt_activate` activates only the objects it is given: other inactive objects that SAP proposes along, e.g. of another package, stay inactive and are only named), `'components'` the installed software components with release and support package (as ARC-1's `SAPDiagnose` and `SAPRead`).
- **Debugging** (experimental): while the ABAP debugger in Eclipse is stopped, `debug_context` gives the model the current line, the call stack, the variables of the current frame (tables and structures two levels deep, at most 10 rows; one variable in full with `variable`, e.g. `LT_ITEMS/[3]`), the exception it stopped at and the breakpoints. `debug_breakpoint` sets or removes a line breakpoint through Eclipse's own *Toggle Breakpoint* command in the open editor of the object, and `debug_step` steps into, over, out or resumes. Bella reads the session through Eclipse's debug framework, not through internal SAP APIs. Variable values reach the model provider, so `debug_context` asks first like table contents (not in the *Read data* mode); `debug_breakpoint` asks, and `debug_step` asks in every mode, because resuming may run `COMMIT WORK`. The model suggests breakpoints with the reason before it sets them. *Bella: Explain debugger state* in the context menu of the Debug and Variables views sends the state to the chat; *Analyse newest short dump* (Bella menu) reads the newest ST22 dump, finds the cause and proposes a fix. When the debugger stops at an exception, a notification offers an analysis (switch it off under *Preferences > Bella*); nothing is sent before you click it.
- **Testing services** (experimental): `adt_diagnose 'odata_request'` sends a GET to an OData service of the system (`/sap/opu/odata/…` or `/sap/opu/odata4/…`, e.g. `$metadata` or an entity set with `$top`) and returns the status, the answer and the `sap-statistics` timing split with a verdict where the time goes (database, ABAP, Gateway framework, authorization), as ARC-1's `SAPDiagnose 'odata_perf'` does. Because the answer is business data, Bella asks first like for table contents. `adt_http_send` sends POST, PUT, PATCH or DELETE to a service of the system (OData, `/sap/bc/rest/…`, own ICF nodes) to test creating, changing or deleting; it fetches the CSRF token in the same session and always asks, also in Automode, and Planning Mode and *Diff mode only* refuse it. Both take only host-relative paths on the connected system and run with your ADT logon; ADT and gCTS paths (`/sap/bc/adt`, `/sap/bc/cts_abapvcs`), logon parameters and the headers `Authorization`, `Cookie` and `x-csrf-token` are refused, and cookies and tokens of the answer do not go to the model. They have no package scope, since a URL names no repository object. Whether a service accepts requests through the ADT connection, and the CSRF token of the ADT session, depends on the system; this was tested against a simulated backend only.
- **Transports and packages**: `adt_transport_manage` creates a workbench request (with the package's route or a target) or with `request_type` `W` a customizing request (with an optional target; Bella reads back that SAP really made it a customizing request; not on 7.50), gives a request and its open tasks to another owner, deletes a request or removes one object from it, and always asks; releasing stays impossible. `adt_transports 'layers'` and `'targets'` list transport layers and targets. `adt_package_manage` creates a package (super package, software component, transport layer) and deletes one after asking.
- **Git**: `adt_git` lists abapGit repositories and checks one, and reads gCTS repositories, branches, history and objects. `adt_git_write` clones, pulls, switches branches and pushes (all or chosen objects) through abapGit's ADT backend and always asks. Bella never passes Git credentials; repositories that need them must have them stored in the SAP system.
- **RAP and UI5**: `adt_rap 'generate_handlers'` adds the handler methods a behavior definition requires (actions, determinations, validations, instance features and authorizations) to the local types of the behavior pool, as Eclipse's quick fix does; `publish_srvb` and `unpublish_srvb` publish an OData service binding. `adt_rap 'generate_service'` runs SAP's RAP service generator (ADT's *Generate ABAP Repository Objects*) on a database table and creates a complete OData UI service (CDS views, behavior definitions and pool, draft table, metadata extension, service definition and binding) or Web API service in one call, from SAP_BASIS 7.58: first with `dry_run`, which runs SAP's validation and lists the planned objects, then for real; `changes` renames objects with the keys of the dry run's input. Bella checks package, transport request and that every planned object is new before the run, sends the run once and reads every planned object back. `adt_read_source` of a service binding with `include` `service_info` shows per service version the publication state, URL and entity sets with their navigations. Ported from ARC-1 1.11 (verified there on 7.58, 8.16 and BTP); in Bella tested against a simulated backend only. `adt_ui5` lists BSP/UI5 apps, reads their files and the deploy information, and reads Fiori launchpad catalogs, groups and tiles (read only, as in ARC-1).
- **Fiori launchpad customizing**: `adt_flp_manage` creates catalogs, groups and static app launcher tiles, adds a tile to a group and deletes catalogs through SAP's page builder service; Bella always asks first, also in Automode (as ARC-1's `SAPManage` `flp_*`). Read the launchpad with `adt_ui5`.
- **Whole packages**: `adt_run_unit_tests` and `adt_atc_check` take a `package` instead of a `name` and run over all its classes, programs and function groups (ATC also interfaces, CDS and RAP objects, tables, data elements and domains), with `include_subpackages` also over its subpackages, as ARC-1's `unittest_ci` and `atc_ci` do. Bella collects the objects through ADT's repository search, so the result says how many objects ran; includes and function modules run with their program or group. Large packages run in requests of 50 objects, at most 300 objects per call, and the result lists at most 200 ATC findings, most important first, with the counts per priority. With a development package set, only that package runs, and customer objects of its subpackages are left out.
- **CI reports**: `adt_run_unit_tests` with `format` `junit` runs the harmless tests of an object or package through SAP's ABAP Unit CI API and `adt_atc_check` with `format` `checkstyle` runs ATC over a package through SAP's ATC CI API; both give a pass/fail verdict (ATC fails on `fail_on`, default error) and with `include_report` SAP's JUnit or Checkstyle XML. A run whose report cannot be read completely is reported as incomplete, never as passed (as ARC-1's `unittest_ci` and `atc_ci`).
- **Transport review**: `adt_transports` lists requests, `adt_transport_review` collects a review dossier for one: per source the diff between the version in the request and the version before it (version choice as in ARC-1's transport diff), syntax check, ATC and ABAP Unit in one run each, objects not activated, and customer objects the changed code uses that are missing, inactive or held in another open request. The review answer starts with the verdict and at most five blocking and five should-fix points, then an overview table per object, then the details.

**Compared with ARC-1:** Bella's tools now cover what ARC-1's `SAPRead`, `SAPSearch`, `SAPContext`, `SAPQuery`, `SAPNavigate`, `SAPWrite` (create, metadata, class and unit surgery, `edit_content`, the RAP service generator, text elements, delete), `SAPActivate` (incl. publishing service bindings), `SAPDiagnose` (incl. `odata_perf` as `adt_diagnose 'odata_request'`), `SAPTransport` (without releasing), `SAPManage` (packages), `SAPGit` and the quick fixes and pretty printer of its dev tools offer, plus a package allowlist for writes and changing requests to services (`adt_http_send`). Bella reads and writes the same repository object types as ARC-1. ARC-1's 12 tools are grouped by intent; Bella keeps reading and writing in separate tools (so the chat modes and rules can tell them apart) but groups related reads, e.g. transports in `adt_transports` and short dumps in `adt_diagnose`. Risky actions ask in every chat mode. ARC-1 is still worth adding for the real abaplint rule set (`SAPLint`; Bella has its own smaller rule set), a central audit log and rate limits, or when the tools should run on a server instead of in Eclipse. The ADT requests of the new tools follow ARC-1 and were tested against a simulated backend only; the OData services (UI5 deploy information, launchpad) and gCTS live outside ADT and may not be reachable through ADT's connection on every system.

### Ground rule: open objects are only changed in the editor

- **Code for an open method or class goes only into the Eclipse editor**, never directly into the SAP system. The editor holds the lock on the object.
  - A diff preview first shows old and new side by side (can be switched off).
  - Afterwards the editor is dirty: nothing is saved or activated. `Ctrl+Z` undoes the change.
  - You save and activate as usual with `Ctrl+S` and `Ctrl+F3`.
- If Claude tries to change an open object through a tool in the chat, Bella's **router** redirects the write into the editor.
- **Objects that are not open** may be written, created and activated in the SAP system, after you confirm.

## Architecture: who calls whom

<p align="center"><img src="docs/architecture.svg" alt="Architecture: developer, Eclipse with ADT editor and Bella, Claude, optional ARC-1, SAP system"></p>

1. and 2. Bella reads the source from the ADT editor and writes suggestions only into its buffer.
3. **Only Bella calls the model.** Prompt, code context and tool list go out; text and `tool_use` requests come back. With the Claude subscription or GitHub Copilot, the local Claude Code CLI or Copilot CLI makes this call for Bella.
4. Optionally Bella runs tool requests through ARC-1 or another MCP server. The other way round, if you switch it on, programs on your computer such as Claude Code call Bella's tools; their model then runs in that program, and the tools still run in Eclipse with your confirmation.
5. Tools reach the SAP system in one of two ways:
   - **5a (default):** Bella's own `adt_*` tools use the ADT communication layer with the logon of your ABAP projects, including SSO. There is no second logon and no extra process.
   - **5b (optional):** ARC-1 talks to the SAP system and adds audit, rate limits and a package allowlist.
6. You save and activate open objects yourself in ADT.

**The model never talks to the SAP system directly.** Your system does not need to be reachable from the internet.

<p align="center"><img src="docs/sequence-tool-call.svg" alt="Sequence of a tool call"></p>

### Tool policy

| Tool | Default |
|---|---|
| Read and check (`adt_search_objects`, `adt_read_source`, `adt_context`, `adt_syntax_check`, `adt_run_unit_tests`, `adt_atc_check`, `adt_text_elements`, `adt_quickfix`, `adt_format`, `adt_navigate`, `adt_object_info`, `adt_transports`, `adt_transport_review`, `adt_diagnose`, `adt_git`, `adt_ui5`, `abap_lint`; ARC-1: SAPRead, SAPSearch, …) | runs automatically |
| Table contents, long texts, application logs and service answers (`adt_table_contents`, `adt_diagnose` 'odata_request'; ARC-1: SAPQuery) | asks first |
| Write, create, activate (`adt_write_source`, `adt_edit_code`, `adt_create_object`, `adt_write_metadata`, `adt_write_text_elements`, `adt_activate`, `adt_rap`, `adt_package_manage` 'create'; ARC-1: SAPWrite, SAPActivate, …) | asks first |
| Delete objects, create or change transport requests, Git clone/pull/push, delete packages, start traces, change system settings, send changing requests to services, change the launchpad (`adt_delete_object`, `adt_transport_manage`, `adt_git_write`, `adt_package_manage` 'delete', `adt_trace_control`, `adt_format_settings`, `adt_http_send`, `adt_flp_manage`; rules with `ASK`, also for ARC-1's matching actions) | asks in every chat mode, also in Automode |
| Release transports | always refused |

The chat mode can tighten or loosen this (see *Chat modes*); refusals stay refusals in every mode.

Ids the model passes for a short dump, a trace or a gateway error are checked before they go into an ADT URL: decoded once, they may not contain dot segments, a query, a fragment, a backslash or control characters (dumps and traces not even a slash), and they are encoded again as a whole. No ADT request leaves Bella with a `.` or `..` path segment, also percent-encoded (as ARC-1 since GHSA-r7hv-jxhp-8xh8).

- Add your own rules under *Preferences → Bella → SAP-Tools & ARC-1*, one per line as `pattern=AUTO|CONFIRM|ASK|DENY`; `ASK` asks even in Automode, and `tool:action=…` matches only one action of a multi-purpose tool (e.g. `mcp_arc1_SAPTransport:create=ASK`). Rules that still name tools Bella has merged, also through a wildcard such as `adt_short_dump*`, keep their effect on exactly the calls they covered: `adt_short_dumps` applies to `adt_diagnose 'short_dumps'`, `adt_where_used` to `adt_navigate 'references'`, `adt_transport_info` to `adt_transports 'for_object'`, `adt_list_transports` to `adt_transports` 'list', 'layers' and 'targets', `adt_settings_write` to `adt_format_settings`.
- **Development package**: a chat works in one package. The bar above the chat shows the SAP system the chat works in (a drop-down), next to package and transport request. Only your own open workbench requests can be chosen there or recorded with `adt_dev_package`; customizing requests are refused. With an object from the editor in the chat it is the package of the first such object, unless you named a package before (then that one stays and the editor object is only context); switching to another include or class later keeps package and request, and changes to objects of other packages are refused. Without an editor object Bella asks you which package to develop in and records your answer with `adt_dev_package` (you confirm it, also in Automode). Customer objects (Z*, Y*) of other packages are ignored: the search lists their names only as taken, `adt_context` and the class hierarchy and where-used list of `adt_navigate` leave them out, and changing them is refused, as is any write before the package is known. Before Bella reads one of them (also as a table in a `SELECT` of `adt_table_contents`, or a whole package), it asks you: if you allow it, customer objects of that package can be read for the rest of the chat and also show up in search, context and navigation; Bella still never changes them. The permission covers reading and ATC, not ABAP Unit: unit tests run code and stay in the development package. It holds for that package only; a subpackage is asked for on its own, and a package run with `include_subpackages` names the packages it left out. The source search covers an allowed package when you name it in `package`. If you decline, Bella does not ask again for that package in this chat and tells the model so. A question that could not be shown (e.g. the chat view was closing) counts as not asked. The editor actions leave such objects out of the definitions they load, too; if the package of the edited object cannot be read, they load the definitions without this filter.
- **Chat input**: spans the whole view, with *Send*, *Stop*, *Planning Mode* and *New chat* in one row below it (two rows in a narrow view).
- **New chat** (button next to *Planning Mode*, also in the view's toolbar): starts over; the model forgets the conversation, a running answer stops, package and transport request are reset. The chat before is kept in the chat history.
- **Chat history** (*Chats ▾* below the input, or the clock in the view's toolbar): the last chats with their age, and *All chats…* to filter, open or delete them. An opened chat shows what you saw (answers, tool calls, answered questions, code blocks with their buttons) and goes on where it stopped: with an API key or an OpenAI-compatible endpoint and the same model Bella takes the conversation over as it was; otherwise (Claude subscription, GitHub Copilot, another model) the next message carries the conversation so far as text. Package and transport request of the chat are set again with the usual checks, and its chat mode unless it writes without asking. Chats are saved in `<workspace>/.metadata/.plugins/de.kiliantaubmann.bella.ui/chats/`; *Preferences → Bella* switches the history off and sets how many chats are kept (default 50).
- **Fewer tokens per request**: the editor source goes with a question only if it changed since an earlier question of the chat; otherwise only the object and the selection are sent (with the Claude subscription or Copilot again in full after the CLI had to start a new conversation). With a Claude API key also: tools most chats never need (abapGit, gCTS, UI5, switching traces on, sending HTTP requests, RAP handlers, quick fixes, text elements, transport and package management, formatter settings, launchpad changes) load only when the model searches for them (tool search, Claude 4.5 and later except Claude Haiku 4.5); the full list of object types is described once instead of with every tool. In long chats Claude clears old tool results server-side once a request exceeds 150,000 tokens, keeping the last six and the answered questions; Bella's own history stays complete. The tool list stays the same during a chat even when an MCP server is unreachable, so the prompt cache keeps hitting. Style hints that repeat go with a write's result once, with all their lines.
- **Token usage**: a small circle below the input, right of the status line, fills up clockwise as the chat's context window fills (amber from 80%, red from 95%). Its tooltip, or a click on it, shows the numbers: the context (e.g. "Context: 34,120 of 1,000,000 tokens (3%)") and the tokens of the whole chat, input (with the part read from the prompt cache) and output, summed over all model requests including those for tool calls. Each chat has its own numbers: *New chat* empties the circle, an opened chat from the history shows its last state again. The numbers come from the backend: with an API key and the Claude subscription, input, output, cache and context are shown; GitHub Copilot reports input and output, and the context only if the CLI sends it; OpenAI-compatible endpoints report input and output, and the context window of a non-Claude model is unknown, so the circle stays empty and the tooltip shows the tokens only. *Preferences → Bella → Show the context circle* hides it.
- **Questions with options** (`ask_user`): when a decision is yours and Bella cannot settle it from the code or the system (which approach, package or object, what a requirement means), it asks one to four questions with two to four options each, recommended option first, as Claude Code's AskUserQuestion. The menu appears in the answer: click an option, or use ↑/↓ and Enter or the digits, Space ticks options of a question that allows several, the last line takes your own answer, Esc dismisses. It runs in every chat mode, also in Planning Mode (before the plan), and with every provider.
- **Transport request**: before the first change in a non-local package Bella asks you which request to use; only your own open requests are accepted, every write uses that request (Bella fills it in), and a different one is refused. A new package can be created before a development package is set, with one of your own open requests; it then becomes the chat's development package with that request. A new chat starts without package and request.
- **Package bar above the chat**: shows the chat's SAP system, development package and transport request, whoever set them, and a note in the chat marks each change of package or request. Pick the system in its drop-down from the projects you are logged on to: SAP tools without an explicit system then work there, also when an editor of another system is active; another system clears package and request, and an editor object of another system is then only context. Type a package (Enter) or pick one of your last ten, search the system with **…**, and choose one of your own open requests in the drop-down; Bella checks them like `adt_dev_package` and the next message tells the model, so it does not ask again. With an editor object in the chat the package is locked; the bar is locked while Bella answers. It reads package and request again when you return to the chat (e.g. after logging on), the list of open requests at most once a minute; **↻** next to the drop-down reads systems and open requests again at once, e.g. after creating a request in SE09.
- **Allowed packages** (same page, default `$TMP, Z*, Y*`): Bella's tools write, create and activate only there; other writes are refused before you are asked. Empty allows all packages. Writing into an open editor is not affected.
- With ARC-1, its server-side safety flags apply in addition.

<p align="center"><img src="docs/screenshots/preferences-sap-tools.png" width="760" alt="Preferences page SAP-Tools and ARC-1 with MCP servers and tool policy"></p>

## Installation

Requirements:
- Eclipse 2026-09 or newer with Java 21
- SAP ABAP Development Tools
- on Linux also WebKitGTK (`libwebkit2gtk-4.1`) for the chat

**From the update site (recommended):**

1. In Eclipse: *Help → Install New Software… → Add…*, name *Bella*, location:
   ```
   https://bella.kilian-taubmann.de/
   ```
2. Install both features:
   - **Bella**: chat, editor actions, completion, MCP/ARC-1.
   - **Bella ADT integration**: Bella's own SAP tools through the ADT logon. Requires ADT.
3. Restart Eclipse. New versions then arrive through *Help → Check for Updates*.

**From a ZIP (offline):** download `bella-update-site-vX.Y.Z.zip` from [Releases](https://github.com/ktaubmann/Bella/releases), do not unzip it, and choose *Add… → Archive…* instead of entering the address. *Check for Updates* does not find new versions of a local ZIP; install the next ZIP the same way.

Bella does not ship or download ADT. The update site contains only Bella's own bundles, and they accept any installed ADT version, so an existing ADT installation is left as it is. To be on the safe side, you can untick *Contact all update sites during install to find required software* in the install dialog; Eclipse then only looks at Bella's update site.

## Setup

*Window → Preferences → Bella*

<p align="center"><img src="docs/screenshots/preferences-provider.png" width="760" alt="Bella preferences with the provider drop-down (Claude API key, Claude subscription, GitHub Copilot, OpenAI-compatible) and the Claude subscription settings"></p>

- **Provider** (drop-down at the top): *Claude (API key)*, *Claude subscription (Claude Code CLI)*, *GitHub Copilot (Copilot CLI)* or *OpenAI-compatible*. The page only shows the fields of the selected provider, plus a note on code completion.
- **Claude (API key)**:
  - Enter an API key from [console.anthropic.com](https://console.anthropic.com/settings/keys). It is stored encrypted in Eclipse secure storage.
  - Default models: `claude-opus-5` for chat and code, `claude-haiku-4-5` for fast completion.
  - Effort and the server-side fallback model for declined requests can be set.
  - *Keep the prompt cache for an hour* (off by default): Claude keeps the chat's prompt cache for an hour instead of five minutes. Each cache write then costs 2x instead of 1.25x the input price, but a pause of more than five minutes no longer sends the whole chat again at full price. Worth it if you often pause between questions or tools run long (ATC over a package); the log (*Preferences → Bella → Log*) notes each request that missed the cache.
- **Claude subscription** and **GitHub Copilot**: see the next sections.
- **OpenAI-compatible** (optional): base URL, key and model, e.g. `http://localhost:11434/v1` for Ollama. The source code then stays in-house.
- **Languages**:
  - User interface: like Eclipse or fixed. Menus switch right away, no restart needed.
  - Answers: like the user interface, like the question, or fixed.
  - ABAP comments in generated code: separate setting, English by default.
- **Editor**: diff preview, automatic completion while typing and its delay.

### Claude subscription instead of an API key

With a Claude subscription (Pro, Max, Team or Enterprise) you do not need an API key. Bella then uses the locally installed [Claude Code CLI](https://claude.com/claude-code), which handles logon and billing through your subscription.

1. Install Claude Code and log in once in a terminal:
   ```bash
   claude auth login        # log in with your Claude account in the browser
   ```
   If Eclipse does not see this logon (e.g. a different user), `claude setup-token` creates a long-lived subscription token. Enter it in Bella as *Subscription token*; it is kept in secure storage.
2. Choose *Preferences → Bella → Provider: Claude subscription (Claude Code CLI)* and click **Check**. The status line shows e.g. "logged in (max)".
   - You only need to set the path to `claude` if Bella does not find it. Bella searches `PATH`, `~/.local/bin`, `/opt/homebrew/bin`, `/usr/local/bin` and on Windows `%USERPROFILE%\.local\bin` and `%APPDATA%\npm`.
     To find the path, run `(Get-Command claude).Source` in PowerShell or `which claude` on macOS/Linux, and paste the result (or use **Browse…**). If the command is not found, the CLI is not installed yet, or the terminal was opened before the installation: open a new one.
   - Models: alias or full ID, default `opus` for the chat and `haiku` for completion. Which models are available depends on your plan.

What happens:

- Bella starts `claude` headless (`-p`, `stream-json`) in its own working directory in the Eclipse workspace metadata. One CLI process runs per chat; *New chat* ends it.
- The CLI's built-in tools are switched off (`--tools ""`), so Claude can neither read files nor run commands.
- The CLI gets Bella's SAP tools through a **local MCP server** inside Bella. It listens on `127.0.0.1` only and requires a random token. Other MCP configurations of the user are ignored (`--strict-mcp-config`).
- Every tool call passes the same rules as with an API key: tool policy, confirmation dialog and the router for open objects (code only goes into the editor).
- The CLI waits up to 30 minutes for a tool call, the confirmation dialog included. If it stops waiting anyway (timeout, stopped turn), the open confirmation dialog closes and the call does not run, even if it is allowed later. A call that was already running when the CLI gave up is reported to the model with the next tool call, so it does not repeat a create that went through.
- Bella removes an `ANTHROPIC_API_KEY` from the CLI's environment so that the subscription is really used.

Limits:

- **Completion:** every suggestion starts the CLI and takes 2–5 seconds. With the subscription there are therefore no automatic suggestions while typing, only on `Ctrl+↑`.
- Your subscription's usage limits apply. When the limit is reached, Bella says so in the chat.
- *Stop* interrupts the running answer. If the CLI does not react within 3 seconds, Bella ends the process; the next message then starts without the earlier conversation, and Bella tells you.

### GitHub Copilot subscription

With a GitHub Copilot subscription, Bella uses the locally installed [GitHub Copilot CLI](https://github.com/features/copilot/cli). It handles logon and billing through your Copilot plan, and you can pick any model your plan offers (Claude, GPT and others).

1. Install the Copilot CLI and log in once in a terminal:
   ```powershell
   winget install GitHub.Copilot      # Windows; or: npm install -g @github/copilot, brew install copilot-cli
   copilot login                      # opens the browser
   ```
   Instead of `copilot login` you can create a fine-grained personal access token with the **Copilot Requests** permission and enter it in Bella as *Token*. Classic `ghp_` tokens are not supported.
2. Choose *Preferences → Bella → Provider: GitHub Copilot (Copilot CLI)* and click **Check**. The status line shows "logged in", the CLI version and the models your plan offers.
   - You only need to set the path to `copilot` if Bella does not find it. Bella searches `PATH` and on Windows also `%LOCALAPPDATA%\Microsoft\WinGet\Links` and `%APPDATA%\npm`.
     To find the path, run `(Get-Command copilot).Source` in PowerShell or `which copilot` on macOS/Linux, and paste the result (or use **Browse…**). Typical results: `C:\Users\<you>\AppData\Local\Microsoft\WinGet\Links\copilot.exe` (winget) or `C:\Users\<you>\AppData\Roaming\npm\copilot.cmd` (npm). If the command is not found, open a new terminal after the installation.
   - Models: leave empty for the Copilot default, or enter a model ID from the list shown by **Check**.

What happens:

- Bella starts `copilot --acp` (Agent Client Protocol) in its own empty working directory in the Eclipse workspace metadata. One CLI process runs per chat; *New chat* ends it.
- The CLI's own abilities are switched off: no shell commands (`--deny-tool shell`), no file changes (`--deny-tool write`), no web access (`--deny-tool url`), no GitHub MCP server and none of your own Copilot MCP servers.
- The CLI gets Bella's SAP tools through the same **local MCP server** as the Claude subscription (loopback only, random token), registered with `--additional-mcp-config` from a file only you can read, which Bella deletes when the process ends. Tool policy, confirmation dialog and the router for open objects apply as usual. Bella rejects every other action the CLI asks permission for and says so in the chat.
- As with the Claude subscription, the CLI waits up to 30 minutes for a tool call (by default it gives up after three minutes, in older versions after one). If it stops waiting anyway, the confirmation dialog closes and the call does not run; a call that was already running is reported to the model with the next tool call.

Limits:

- **Premium requests:** every chat message, explanation or completion counts against your Copilot plan's premium requests, depending on the model.
- **Completion:** every suggestion starts the CLI and takes a few seconds, so there are no automatic suggestions while typing, only on `Ctrl+↑`.
- *Stop* cancels the running answer; if the CLI does not react within 3 seconds, Bella ends the process and the next message starts a new conversation.

### Project conventions

Under *Preferences → Bella → Project conventions* you describe your project for Bella, for all systems and per ABAP project (a system's settings are added to those for all systems):

- **Project information** (Markdown): package structure, architecture, dos and don'ts. Bella gives it to the model in the chat and in the editor actions.
- **Naming rules**, one per line as `kind = pattern, pattern` (`*` any characters, `?` one character), e.g.
  ```
  class = ZCL_SD_*
  local_data = lv_*, lt_*, ls_*, lo_*, lr_*
  importing = iv_*, it_*, is_*, io_*
  field_symbol = <ls_*>, <lv_*>
  test_class = ltc_*
  ```
  *Insert standard rules* fills in common SAP conventions. The model follows the rules, and the style check (`abap_lint`, diff preview) reports names that break them: data by where it is declared (local, global, attribute), constants, field symbols, types, methods and their parameters, local and test classes, and the names of programs, global classes and interfaces.
- **Derive from package…** reads the objects and a few sources of a package and lets the model propose both parts; review them before you apply.
- **ATC check variant** for *Check with ATC and fix…*, the transport review, *Review code* and `adt_atc_check`. A system's own variant wins over the one for all systems; left empty, Bella uses the system's default variant. Useful when the default variant runs remote checks through a central check system that cannot be reached (RFC destination errors).

The parameters of ATC check variants (e.g. a naming check) cannot be read through ADT, so they cannot be imported; findings of such a check are fixed with *Check with ATC and fix…*.

### Bella's tools in other programs (MCP)

Bella can offer its SAP tools to other programs on your computer, e.g. Claude Code in a terminal, the GitHub Copilot CLI, VS Code or Cursor. They then work through your ADT logon in Eclipse, under the same rules as Bella's chat.

1. *Preferences → Bella → MCP for other programs*: tick *Offer Bella's tools to other programs (MCP)*, keep or change the port (default 47011) and choose the mode, then *Apply*. A changed port is also saved when you copy a command or write the Copilot configuration, so the server listens where the program will call. The status shows the address, e.g. `http://127.0.0.1:47011/mcp`.
2. Choose your shell (bash/zsh, PowerShell, cmd) and copy the suggested command. It contains the token:
   - **Claude Code**: `claude mcp add-json --scope user bella-adt '{"type":"http","url":"http://127.0.0.1:47011/mcp","headers":{"Authorization":"Bearer …"},"timeout":1800000}'` registers the server for all your projects; in PowerShell and cmd the JSON goes in through standard input. The timeout lets a call wait for your confirmation in Eclipse.
   - **GitHub Copilot CLI**: `copilot --additional-mcp-config @<file>` starts Copilot with the server; Bella writes the file, readable only by you, when you copy the command, so the token stays out of your shell history. *Add to Copilot configuration* instead enters it in `~/.copilot/mcp-config.json` (or `$COPILOT_HOME`), keeping your other servers and making the file readable only by you, so a plain `copilot` has it.
   - **Other programs**: *Copy JSON* gives the `mcpServers` entry for VS Code, Cursor and others.
3. Eclipse must be running and logged on to the SAP system while you use it.

What applies:

- **Only this computer, only with the token.** The server listens on `127.0.0.1` only and refuses requests without the token and requests a web page could send (a foreign `Origin` or `Host`, e.g. DNS rebinding). The token is kept in Eclipse's secure storage (if that fails, the status says so and the token holds until Eclipse restarts); *New token* replaces it, and programs set up with the old one are refused until you run the new command. The server is off by default.
- **Bella's own tools only**: the SAP tools (`adt_*`), the style check and the debugger. Not `ask_user` (it belongs to the chat) and not the tools of MCP servers Bella itself uses, such as ARC-1.
- **Mode**: *Read only* (as Planning Mode), *Diff mode only*, *Ask before changes* (default) or *Read data without asking*. Modes that change something without asking (*Write and activate*, Automode) are not offered to other programs.
- **Confirmation in Eclipse**: every change asks in Eclipse, also where your tool policy lets the chat run it without asking (`AUTO` rules, e.g. for `adt_edit_code`). The dialog names the program that called (*Claude Code wants to change something in the SAP system through Bella*); with several programs connected at once, each one keeps its own name. Switch to Eclipse when the terminal waits. Your `DENY` and `ASK` rules apply, and so do Bella's default `ASK` rules, e.g. for setting the package with `adt_dev_package`, even where your own rule allows a tool. Objects open in an editor are only changed in the editor, and that also asks first. If Eclipse has no window to ask in, the program is told that nobody was asked, not that you declined.
- **Package and transport request of the chat**: other programs work in the development package and request shown above Bella's chat. Choose them there before you let another program write; otherwise it is asked to name a package, which Bella records only after your confirmation in Eclipse. If a program sets them with `adt_dev_package`, the chat shows the change. Reading customer objects of other packages needs the chat view to be open, because Bella asks there.

A first try in Claude Code: start `claude` in any folder, check with `/mcp` that `bella-adt` is connected, then ask e.g. *Read class CL_ABAP_CHAR_UTILITIES with bella-adt and explain its constants.*

If something does not work:

| Symptom | Cause and remedy |
|---|---|
| The program cannot connect (connection refused) | Eclipse is not running, or the server is switched off. The status on the preference page says which. |
| `401 Unauthorized` | The token was renewed. Copy the command again and run it. |
| Status *Could not start on port 47011* | Another program uses the port. Choose another one, *Apply*, and run the copied command again. |
| A call waits and nothing happens | The confirmation dialog is open in Eclipse, possibly behind other windows. Claude Code and Copilot wait up to 30 minutes. |
| No `adt_*` tools, only style check and debugger | The feature *Bella ADT integration* is not installed. |
| The tools answer that no system is logged on | Log on to the ABAP project in Eclipse; Bella never logs on itself. |
| Eclipse asks for a secure storage password | Eclipse encrypts the token like your API keys; depending on the system it asks once for the master password of its secure storage. |

To remove it: switch it off in Eclipse; in Claude Code `claude mcp remove --scope user bella-adt`; for Copilot delete the `bella-adt` entry in `~/.copilot/mcp-config.json` (only if you added it there).

### Connecting ARC-1 (optional)

Under *Preferences → Bella → SAP-Tools & ARC-1 → Add…*:

- **HTTP**: URL of the ARC-1 server, e.g. locally `http://localhost:3000/mcp` or a BTP instance, optionally with a bearer token.
- **stdio**: Bella starts ARC-1 itself, e.g. with `npx -y arc-1@latest`. Configure the SAP connection as described in the [ARC-1 documentation](https://github.com/arc-mcp/arc-1).

Bella does not start ARC-1's HTTP server itself. If the server is not reachable, the chat shows this once with the URL, and **Test** shows the same message. When the server comes back, or after it was restarted, Bella reconnects on the next question.

**Test** lists the tools a server offers. When two tools offer the same capability (e.g. reading source code), Bella's ADT tools win by default. You can prefer ARC-1 instead, e.g. when governance should run centrally through ARC-1.

## Troubleshooting: log file

When something does not work, switch on the log under *Preferences → Bella → Log file* (it is off by default) and repeat what went wrong.

- **Normal** records what Bella does, with status, duration and errors:
  - model requests: provider, model, tokens, stop reason,
  - tool calls with the policy decision,
  - every ADT request with path and HTTP status, plus the SAP error text,
  - Claude Code and Copilot CLI processes with command line, exit code and stderr,
  - MCP connections.
- **Details** (a second checkbox) adds the content: prompts, answers, tool input and output, source code and every protocol line of the CLIs. Only switch it on while you reproduce a problem.
- API keys, tokens, passwords and authorization headers (also `x-csrf-token`, `Proxy-Authorization`, and every scheme such as Basic, Bearer, Negotiate or NTLM) are removed from every entry. Environment variables are logged by name only.
- **Masking** (same page, on by default): confidential data in the log is replaced with placeholders, so you can attach the file to a bug report. The model still gets the real data.
  - Customer objects (Z*, Y*): `ZCL_ACME_ORDER` → `ZCL_MASK1`, `zcl_acme_order` → `zcl_mask1`.
  - System data: SID, ABAP project and logon user → `MASKSYS2`, `MASKUSER3`.
  - E-mail addresses and IBANs → `maskmail4@example.invalid`, `MASKIBAN5`; with this option also user names SAP gives in its messages ("locked by user MUELLER"), but not ABAP code such as `DATA user TYPE syuname`.
  - Own terms (company, customer, project, namespace such as `/ACME/`), one per line → `MASKTERM6`, `/MASK7/`.
  - A value keeps its placeholder for the Eclipse session, so you can follow an object through the log. Names of people in free text, comments or string literals are only masked if you add them as terms.
- The file is `bella.log` in `<workspace>/.metadata/.plugins/de.kiliantaubmann.bella.ui/`. The preference page opens it, opens its folder or clears it; the chat view menu (▾) has *Open log*. At 5 MB it moves to `bella.log.1`.
- Please attach the file to a bug report. Errors also still go to Eclipse's *Error Log* view.

## Security and privacy

- The selected model provider receives your question, source excerpts from the editor and tool results. With Ollama everything stays local.
- API keys and tokens are kept in Eclipse secure storage, not in plain-text preferences.
- Bella never opens an SAP logon itself. Tools only use projects that are already logged on.
- Bella opens no network port unless you switch on *MCP for other programs*. Then it listens on `127.0.0.1` only, with a token, and other programs see the tool results, including source code and, after your confirmation, table contents.
- Writing tools ask first, releasing transports is blocked, and open objects are only changed in the editor.
- The log file is off by default and never contains keys or tokens; with details on it contains source code.
- The chat history stays in the workspace and contains your messages, the answers and shortened tool calls, so also source code. Results of table contents, service answers and debugger values are not stored. Switch it off under *Preferences → Bella*, or delete chats in *All chats…*.
- With a personal subscription (Claude Pro/Max, GitHub Copilot for individuals) the provider's data settings apply. Check whether your chats may be used for model training, and switch that off if your company's code must not be used for it. Anthropic and GitHub do not train on data from API keys or business plans by default.

## Development

```bash
./mvnw verify                 # core, UI, unit tests (without the SAP SDK)
xvfb-run -a ./mvnw verify     # plus the workbench smoke test on Linux
./mvnw -Padt verify           # plus the ADT bundle and the update site
                              #   (downloads ADT from tools.hana.ondemand.com)
python3 releng/i18n/generate.py   # generate translations from releng/i18n/*.py
```

`mvnw` (`mvnw.cmd` on Windows) uses Maven 3.9.16, the version the build and the release workflow use; Maven 3.10 on the GitHub runners did not start the earlier Tycho 4 build.

`-Padt` downloads ADT from SAP's update site; SAP's license terms for these downloads (SAP Developer License Agreement) apply to whoever runs the build. The ADT bundles are only used to compile against and are not part of Bella's update site.

**Release:** every change goes through the branch `test` before it reaches `main`.

1. **Test build:** push the commit to `test`. `test-build.yml` builds it with the ADT integration, runs the tests and replaces the pre-release `test-build` (`bella-update-site-test.zip`), which can be installed like a release for trying it out. It is never offered as an update.
2. **New version:** to release, raise the version in one commit: the root `pom.xml`, the `pom.xml` and `MANIFEST.MF`/`feature.xml` of every bundle, feature and test bundle, the update site's `pom.xml` and `BellaPlugin.VERSION` (e.g. with `./mvnw org.eclipse.tycho:tycho-versions-plugin:set-version -DnewVersion=0.3.0-SNAPSHOT`, then `BellaPlugin.VERSION` by hand). That commit also goes through `test` first.
3. **Release:** once the test build of exactly this commit is green, push the same commit to `main`. `release.yml` runs on every push to `main`: if the version in `pom.xml` has no tag yet, it checks that the commit passed the test build, builds, tags `v<version>` itself and attaches `bella-update-site-v<version>.zip` to a GitHub release. A push to `main` without a new version releases nothing. Without a green test build of the commit the release stops.
4. **Update site:** when the repository variable `PAGES_ENABLED` is `true`, the release publishes the same update site on GitHub Pages (`pages.yml`, address from the variable `UPDATE_SITE_URL`).

*Actions → Release → Run workflow* (on `main` only, with the version as in `pom.xml`) releases again by hand, e.g. after a failed run; pushing a tag `v<version>` works too, and `pages.yml` is then started on `main`, because the `github-pages` environment does not accept deployments from tags. *Actions → Update site → Run workflow* publishes an existing release again.

| Module | Contents |
|---|---|
| `bundles/de.kiliantaubmann.bella.core` | no UI and no ADT: Anthropic and OpenAI-compatible providers (streaming, tool use, prompt caching), Claude Code integration (CLI, `stream-json`, local MCP server), GitHub Copilot integration (Copilot CLI, Agent Client Protocol), tool registry and policy, MCP client (HTTP and stdio), chat tool loop, ABAP scanner, reference finder and style check, prompts, ADT REST client, `adt_*` tools and the context builder |
| `bundles/de.kiliantaubmann.bella.ui` | chat view, context menu, diff preview, router, ghost text, preferences, icons, translations |
| `bundles/de.kiliantaubmann.bella.adt` | the only dependency on the ADT SDK: projects, logon and REST transport as an OSGi service |
| `tests/…core.tests` | unit tests for providers, MCP client and server (also opened for other programs, with the console commands), Claude Code and Copilot sessions (with simulated CLIs), tool loop, ABAP scanner, reference finder, style check, ADT client and context (with a simulated ADT backend), logging and redaction, translations |
| `tests/…ui.tests` | workbench smoke test: commands, chat, preferences (provider drop-down, subscription and Copilot hints), `Ctrl+↑` without key conflict, menus in Bella's language, writing into the editor without saving, style check in the diff preview, log file on/off, router, language switch, MCP server for other programs |

The Claude integration deliberately uses `java.net.http` instead of the Anthropic Java SDK. This keeps the OSGi bundle free of OkHttp, Kotlin and Jackson.

### Status and known limits

- The **GitHub Copilot** integration is tested with a simulated CLI speaking the Agent Client Protocol; handshake, command-line options and the "not logged in" case were checked against the real Copilot CLI 1.0.89. A chat with the Copilot Free plan works.

- The **ADT bundle** compiles in CI (`-Padt`) against the current ADT SDK from SAP's p2 site. Generating, explaining and writing into the editor have been used with a real ABAP system; the SAP tools in the chat (search, where-used, ATC, activation …) still need broader testing.
  - Stateful sessions (for locks) and the object reference of an editor are read via reflection.
  - If an API is missing in your ADT version, Bella reports it in the chat. ARC-1 remains available as a route for the SAP tools.
  - If the connection to the SAP system breaks (network, VPN), ADT may still show the project as logged on. Bella tries a read once more; after that, the tools report the lost connection instead of claiming objects do not exist. Writes are never repeated.
  - Reading DDIC objects and loading definitions for editor actions was tested against a simulated ADT backend. The ADT endpoints for tables, structures and data elements differ between releases, so please report objects Bella cannot read.
- If ADT itself uses `Ctrl+↑` in the ABAP editor, *Preferences → General → Keys* shows a conflict. Change the shortcut there.
- When the chat view is dragged to another place (e.g. the right side) or detached, Eclipse moves its embedded browser, which some browser engines no longer draw afterwards. Bella then replaces the browser and shows the chat again; the scroll position and expanded details are not kept.
- Command names in *Keys* and *Quick Access* still follow the operating system language; Eclipse resolves them before Bella starts.
- **MCP for other programs** was tested with Bella's own MCP client and a workbench test; the console commands follow the documented options of `claude mcp add-json` and the `--additional-mcp-config` option Bella already uses for Copilot, but have not yet been run against the real CLIs in every shell. Please report commands that fail, especially in PowerShell and cmd.
- All translations except German and English were machine-generated. Corrections are welcome.

## License, disclaimer and trademarks

[MIT](LICENSE) © 2026 Kilian Taubmann

Bella's Clean ABAP rules in the prompts are based on SAP's [Clean ABAP style guide](https://github.com/SAP/styleguides) (CC BY 3.0). On top of them the prompts ask for code a beginner understands: no dense one-liners or nested loops, long descriptive names, intermediate variables for complex conditions and calculations, and short comments where the logic needs them. The layout of the transport review report draws on ARC-1's [`sap-transport-review`](https://github.com/arc-mcp/arc-1/tree/main/skills/sap-transport-review) skill (MIT). The ADT requests for creating DDIC objects, quick fixes, the pretty printer, navigation, class surgery, diagnostics (incl. the OData `sap-statistics` verdict), transports, packages, abapGit/gCTS, RAP and UI5, and the extra style rules follow [ARC-1](https://github.com/arc-mcp/arc-1) (MIT, © the ARC-1 authors). Further style rules and the list of function modules with a successor follow [abaplint](https://github.com/abaplint/abaplint) (MIT).

Bella is free software provided as is, without warranty. It can change ABAP code and, after you confirm, write and activate objects in SAP systems. Review what it generates, use it in development systems, and keep your usual transport and review process. You are responsible for the code you save and activate.

Bella is an independent project and is not affiliated with, endorsed or sponsored by SAP, Anthropic, GitHub, OpenAI or the Eclipse Foundation. SAP, ABAP and the other SAP products mentioned are trademarks or registered trademarks of SAP SE (or an SAP affiliate company) in Germany and other countries. Claude and Anthropic are trademarks of Anthropic, PBC. GitHub and GitHub Copilot are trademarks of GitHub, Inc. OpenAI is a trademark of OpenAI. Eclipse is a trademark of the Eclipse Foundation. All other names are trademarks of their respective owners and are used only to describe compatibility.
