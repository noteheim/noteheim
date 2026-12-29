import { history, historyKeymap, moveLineDown, moveLineUp, standardKeymap } from "@codemirror/commands";
import { defineLanguageFacet, Language, syntaxTree } from "@codemirror/language";
import { Annotation, EditorState, StateEffect, StateField, Transaction, type Extension, type Range } from "@codemirror/state";
import { Decoration, EditorView, keymap, placeholder, ViewPlugin, WidgetType, type DecorationSet, type ViewUpdate } from "@codemirror/view";
import { GFM, parser } from "@lezer/markdown";
import { safeLink } from "./markdown";
import { toggle, unmarked } from "./snippet";
import { cells, changes, eraseCell, indent, inText, isRule, link, mark, newline, tableAt, type Change } from "./typing";

/**
 * The field of a snippet. The text is drawn while somebody writes it, and its marks are only shown where the cursor is.
 * Only what is on the screen is drawn, so it doesn't matter how long the text is.
 */

// A line under some text and the start of a list look the same until the first letter is there, and the text would jump.
const language = new Language(defineLanguageFacet(), parser.configure([GFM, { remove: ["SetextHeading"] }]), [], "markdown");

/* ---------- Where the marks are shown ---------- */

/** While a button of the mouse is down nothing moves, or a click would select something. */
const hold = StateEffect.define<boolean>();
const focused = StateEffect.define<boolean>();
interface Near {
  focus: boolean;
  held: boolean;
  /** From, to, from, to… */
  at: number[];
}
const near = StateField.define<Near>({
  create: () => ({ focus: false, held: false, at: [] }),
  update(was, tr) {
    let { focus, held } = was;
    for (const e of tr.effects) {
      if (e.is(hold)) held = e.value;
      if (e.is(focused)) focus = e.value;
    }
    if (focus === was.focus && held === was.held && !tr.docChanged && !tr.selection) return was;
    const at = !focus ? [] : held && was.held ? was.at.map((p) => tr.changes.mapPos(p)) : held ? was.at : tr.state.selection.ranges.flatMap((r) => [r.from, r.to]);
    return { focus, held, at };
  },
});
const touches = ({ at }: Near, from: number, to: number) => {
  for (let i = 0; i < at.length; i += 2) if (at[i] <= to && at[i + 1] >= from) return true;
  return false;
};

/* ---------- What is drawn ---------- */

class Sign extends WidgetType {
  constructor(readonly name: string, readonly text = "") {
    super();
  }
  eq(o: Sign) {
    return o.name === this.name && o.text === this.text;
  }
  toDOM() {
    const el = document.createElement("span");
    el.className = this.name;
    el.textContent = this.text;
    return el;
  }
  ignoreEvent() {
    return false;
  }
}
class Box extends WidgetType {
  constructor(readonly checked: boolean) {
    super();
  }
  eq(o: Box) {
    return o.checked === this.checked;
  }
  toDOM(view: EditorView) {
    const el = document.createElement("span");
    el.className = "cm-sign";
    const box = el.appendChild(document.createElement("input"));
    box.className = "tick";
    box.type = "checkbox";
    box.checked = this.checked;
    box.ariaLabel = "Done";
    box.onmousedown = (e) => e.preventDefault(); // the cursor stays where it is
    box.onclick = (e) => {
      e.preventDefault();
      const { state } = view;
      const line = state.doc.lineAt(view.posAtDOM(el));
      const at = line.from + line.text.search(/\[[ xX]\]\s/) + 1;
      if (at > line.from) view.dispatch({ changes: { from: at, to: at + 1, insert: toggle(state.sliceDoc(at, at + 1), 0) } });
    };
    return el;
  }
}
const hidden = Decoration.replace({});
const style = (name: string) => Decoration.mark({ class: name });
const [bold, italic, struck, code, quiet, anchor, sign] = ["cm-bold", "cm-italic", "cm-struck", "cm-inline", "cm-quiet", "cm-anchor", "cm-sign"].map(style);
const bullet = Decoration.replace({ widget: new Sign("cm-sign", "•") });
const [open, done] = [false, true].map((checked) => Decoration.replace({ widget: new Box(checked) }));
const row = (name: string) => Decoration.line({ class: name });
const [codeLine, firstLine, lastLine, quote, rule, raw, tableRow, tableHead, under, gap, above] = ["cm-code", "cm-code-first", "cm-code-last", "cm-quote", "cm-rule", "cm-raw", "cm-row", "cm-row cm-head", "cm-under", "cm-gap", "cm-gap cm-gap-above"].map(row);
const headings = [1, 2, 3, 4, 5, 6].map((n) => row(`cm-h${n}`));
const levels = new Map<string, Decoration>();
function level(depth: number, hang: boolean) {
  const key = `${depth}${hang}`;
  if (!levels.has(key)) levels.set(key, Decoration.line({ attributes: { class: hang ? "cm-item cm-hang" : "cm-item", style: `--depth: ${depth}` } }));
  return levels.get(key)!;
}
const widths = new Map<number, Decoration>();
function width(depth: number) {
  if (!widths.has(depth)) widths.set(depth, Decoration.mark({ class: "cm-space", attributes: { style: `--depth: ${depth}` } }));
  return widths.get(depth)!;
}

/* ---------- Tables ---------- */

/** The cursor goes over it at once. */
const pipe = Decoration.replace({});
interface Column {
  width: number;
  align: string;
}
const looks = new Map<string, Decoration>();
function cell({ width, align }: Column = { width: 0, align: "left" }) {
  const css = `--width: ${width}px; text-align: ${align}`;
  if (!looks.has(css)) looks.set(css, Decoration.mark({ class: "cm-cell", attributes: { style: css } }));
  return looks.get(css)!;
}
const canvas = document.createElement("canvas").getContext("2d")!;
let measured: { text: string; columns: Column[] } | undefined;
function columnsOf(view: EditorView, text: string): Column[] {
  if (measured?.text === text) return measured.columns;
  const [head, under, ...rows] = text.split("\n");
  const font = getComputedStyle(view.contentDOM).fontFamily;
  const columns = cells(under).map(({ from, to }) => {
    const [, left, right] = /^\s*(:?)-+(:?)/.exec(under.slice(from, to)) ?? [];
    return { width: 44, align: right ? (left ? "center" : "right") : "left" };
  });
  [head, ...rows].forEach((line, i) => {
    canvas.font = `${i ? 400 : 600} 15px ${font}`;
    cells(line).forEach(({ from, to }, c) => {
      // One more letter than there is, so that the next one fits too.
      if (columns[c]) columns[c].width = Math.max(columns[c].width, Math.ceil(canvas.measureText(`${unmarked(line.slice(from, to))}m`).width) + 18);
    });
  });
  measured = { text, columns };
  return columns;
}
/** The line under the head of a table can't be seen, so the cursor doesn't stay in it. */
const jump = EditorState.transactionFilter.of((tr) => {
  if (tr.docChanged || !tr.selection || !tr.selection.main.empty) return tr;
  const { doc } = tr.startState;
  const { head } = tr.selection.main;
  const line = doc.lineAt(head);
  if (tr.isUserEvent("select.pointer") && line.text.includes("|") && !isRule(line.text) && tableAt(doc.toString(), head)) {
    return [tr, { selection: { anchor: line.from + inText(line.text, head - line.from) }, sequential: true }];
  }
  if (!isRule(line.text) || line.number === 1) return tr;
  const was = tr.startState.selection.main.head;
  if (tableAt(doc.sliceString(doc.line(line.number - 1).from, line.to), line.from - doc.line(line.number - 1).from)?.row !== 1) return tr;
  const up = was > line.to || line.number === doc.lines;
  const other = doc.line(line.number + (up ? -1 : 1));
  const column = Math.min(doc.lineAt(was).number === line.number ? 0 : was - doc.lineAt(was).from, other.length);
  // Sideways it goes to the nearest cell, and up or down it stays in its column.
  const [first, last] = [cells(other.text)[0], cells(other.text).at(-1)];
  const at = was === line.from - 1 ? (first?.from ?? 0) : was === line.to + 1 ? (last?.to ?? other.length) : column;
  return [tr, { selection: { anchor: other.from + at }, sequential: true }];
});

function draw(view: EditorView): { decorations: DecorationSet; pipes: DecorationSet } {
  const { state } = view;
  const { doc } = state;
  const here = state.field(near);
  const all: Range<Decoration>[] = [];
  const pipes: Range<Decoration>[] = [];
  const put = (d: Decoration, from: number, to: number) => void (from < to && all.push(d.range(from, to)));
  /** Hidden, or quiet while the cursor is there. */
  const hide = (from: number, to: number, shown: boolean) => put(shown ? quiet : hidden, from, to);
  for (const { from, to } of view.visibleRanges) {
    const lines = (a: number, b: number, f: (line: { from: number; to: number; text: string; number: number }) => void) => {
      for (let line = doc.lineAt(Math.max(a, from)); ; line = doc.line(line.number + 1)) {
        f(line);
        if (line.to >= Math.min(b, to) || line.number === doc.lines) return;
      }
    };
    /** Where lines of code start. */
    const listing = new Set<number>();
    /** The items that the place is in. */
    const items: number[] = [];
    syntaxTree(state).iterate({
      from,
      to,
      enter(n) {
        const { name, from: a, to: b } = n;
        const shown = () => touches(here, a, b);
        const inLine = () => touches(here, doc.lineAt(a).from, doc.lineAt(a).to);
        const parent = () => n.node.parent!;
        if (name.startsWith("ATXHeading")) all.push(headings[+name.slice(10) - 1].range(doc.lineAt(a).from));
        else if (name === "HeaderMark") {
          const end = b + /^[ \t]*/.exec(doc.sliceString(b, doc.lineAt(b).to))![0].length;
          if (a === parent().from) hide(a, end, inLine());
          else hide(a - /[ \t]*$/.exec(doc.sliceString(parent().from, a))![0].length, b, inLine());
        } else if (name === "StrongEmphasis") put(bold, a, b);
        else if (name === "Emphasis") put(italic, a, b);
        else if (name === "Strikethrough") put(struck, a, b);
        else if (name === "InlineCode") put(code, a, b);
        else if (name === "EmphasisMark" || name === "StrikethroughMark" || (name === "CodeMark" && parent().name === "InlineCode")) hide(a, b, touches(here, parent().from, parent().to));
        else if (name === "Escape") hide(a, a + 1, shown());
        else if (name === "Autolink") {
          put(anchor, a + 1, b - 1);
          hide(a, a + 1, shown());
          hide(b - 1, b, shown());
          return false;
        } else if (name === "Link" || name === "Image") {
          const marks = n.node.getChildren("LinkMark");
          // Only with an address: "[this]" is a text.
          if (!n.node.getChild("URL") || marks.length < 3) return;
          const [start, end] = [marks[0].to, marks[1].from];
          if (start === end) return void put(anchor, a, b);
          put(anchor, start, end);
          hide(a, start, shown());
          hide(end, b, shown());
        } else if (name === "URL" && !/^(Link|Image|LinkReference)$/.test(parent().name)) put(anchor, a, b);
        else if (name === "LinkReference") put(quiet, a, b);
        else if (name === "Blockquote") lines(a, b, (l) => all.push(quote.range(l.from)));
        else if (name === "QuoteMark") hide(a, b + (doc.sliceString(b, b + 1) === " " ? 1 : 0), inLine());
        else if (name === "HorizontalRule") {
          if (inLine()) return void put(quiet, a, b);
          all.push(rule.range(doc.lineAt(a).from));
          put(hidden, a, b);
        } else if (name === "Table") {
          if (parent().name !== "Document") return void lines(a, b, (l) => all.push(raw.range(l.from)));
          const columns = columnsOf(view, doc.sliceString(a, b));
          const head = doc.lineAt(a);
          lines(a, b, (l) => {
            if (l.number === head.number + 1) {
              if (touches(here, l.from, l.to)) return void put(quiet, l.from, l.to);
              all.push(under.range(l.from));
              return void put(hidden, l.from, l.to);
            }
            all.push((l.number === head.number ? tableHead : tableRow).range(l.from));
            let end = 0;
            cells(l.text).forEach((c, i) => {
              if (c.from > end) pipes.push(pipe.range(l.from + end, l.from + c.from));
              if (c.to > c.from) put(cell(columns[i]), l.from + c.from, l.from + c.to);
              end = c.to;
            });
            if (end < l.text.length) pipes.push(pipe.range(l.from + end, l.to));
          });
        }
        else if (name === "FencedCode" || name === "CodeBlock") {
          const [first, last] = [doc.lineAt(a), doc.lineAt(b)];
          lines(a, b, (l) => (listing.add(l.from), all.push(codeLine.range(l.from))));
          if (first.to >= from) all.push(firstLine.range(first.from));
          if (last.from <= to) all.push(lastLine.range(last.from));
          if (name === "CodeBlock") return;
          const marks = n.node.getChildren("CodeMark");
          const info = n.node.getChild("CodeInfo");
          if (touches(here, first.from, last.to)) for (const m of [...marks, ...(info ? [info] : [])]) put(quiet, m.from, m.to);
          else {
            // The lines of the marks are only the space around the code.
            if (first.to >= from) all.push(gap.range(first.from));
            if (marks.length > 1 && last.from <= to) all.push(gap.range(last.from));
            if (a < first.to) all.push(Decoration.replace({ widget: new Sign("cm-language", info ? doc.sliceString(info.from, info.to) : "") }).range(a, first.to));
            if (marks.length > 1) put(hidden, marks[1].from, marks[1].to);
          }
        } else if (name === "ListItem") {
          items.push(b);
          const depth = items.length;
          const first = doc.lineAt(a);
          const inner = ["BulletList", "OrderedList"].map((l) => n.node.getChild(l)?.from ?? Infinity);
          const blocks = ["FencedCode", "CodeBlock"].flatMap((l) => n.node.getChildren(l));
          lines(a, Math.min(b, ...inner), (l) => {
            if (l.from > first.from && (l.from >= Math.min(...inner) - (l.text.length - l.text.trimStart().length) || !l.text.trim())) return;
            const space = l.from === first.from ? 0 : /^[ \t]*/.exec(l.text)![0].length;
            const box = space > 0 && !blocks.some((c) => c.from <= l.to && c.to >= l.from);
            all.push(level(depth, box || l.from === first.from).range(l.from));
            if (box) put(width(depth), l.from, l.from + space);
          });
        } else if (name === "ListMark") {
          const depth = items.length;
          const line = doc.lineAt(a);
          const before = /[ \t]*$/.exec(line.text.slice(0, a - line.from))![0].length;
          if (before && depth > 1) put(width(depth - 1), a - before, a);
          const [, gap, box] = /^([ \t]*)(\[[ xX]\][ \t])?/.exec(line.text.slice(b - line.from))!;
          const task = box && n.node.nextSibling?.name === "Task";
          const end = b + gap.length;
          const last = task ? end + box.length : end;
          // One step back from the text, and it's there again.
          if (touches(here, a, last - 1)) put(sign, a, last);
          else if (task) all.push((box[1] === " " ? open : done).range(a, last));
          else if (parent().parent!.name === "BulletList" && gap) all.push(bullet.range(a, last));
          else put(sign, a, last);
        }
      },
      leave: (n) => void (n.name === "ListItem" && items.pop()),
    });
    // Empty lines are lower than others, unless the cursor is in them. Selecting the text around them doesn't change them.
    lines(from, to, (l) => {
      if (l.text.trim() || listing.has(l.from) || l.number === doc.lines || here.at.some((p, i) => !(i % 2) && p === here.at[i + 1] && p >= l.from && p <= l.to)) return;
      all.push((/^ {0,3}#{1,6}([ \t]|$)/.test(doc.line(l.number + 1).text) ? above : gap).range(l.from));
    });
  }
  return { decorations: Decoration.set([...all, ...pipes], true), pipes: Decoration.set(pipes, true) };
}

const drawing = ViewPlugin.fromClass(
  class {
    drawn: ReturnType<typeof draw>;
    constructor(view: EditorView) {
      this.drawn = draw(view);
    }
    update(u: ViewUpdate) {
      if (u.docChanged || u.viewportChanged || u.startState.field(near) !== u.state.field(near) || syntaxTree(u.startState) !== syntaxTree(u.state)) this.drawn = draw(u.view);
    }
  },
  { decorations: (p) => p.drawn.decorations, provide: (p) => EditorView.atomicRanges.of((view) => view.plugin(p)?.drawn.pipes ?? Decoration.none) },
);

/* ---------- Typing ---------- */

export function change(view: EditorView, f: (all: string, from: number, to: number) => Change | null) {
  const { main } = view.state.selection;
  const c = f(view.state.doc.toString(), main.from, main.to);
  if (!c) return false;
  view.dispatch({ changes: { from: c.from, to: c.to, insert: c.text }, selection: { anchor: c.start, head: c.end }, scrollIntoView: true, userEvent: "input" });
  return true;
}
const SIGN = /^([ \t>]*)(?:[-*+]|\d{1,9}[.)])[ \t]+(?:\[[ xX]\][ \t])?/;
/** The start of the text in an item is behind its sign. */
function home(view: EditorView, select: boolean) {
  const { main } = view.state.selection;
  const line = view.state.doc.lineAt(main.head);
  const at = line.from + (SIGN.exec(line.text)?.[0].length ?? 0);
  if (main.head <= at || view.moveToLineBoundary(main, false).head >= at) return false;
  view.dispatch({ selection: { anchor: select ? main.anchor : at, head: at }, scrollIntoView: true });
  return true;
}
/** Backspace takes a sign away at once, because it looks like one letter. */
function unlist(view: EditorView) {
  const { main } = view.state.selection;
  const line = view.state.doc.lineAt(main.head);
  const [all, before] = SIGN.exec(line.text) ?? [];
  if (!main.empty || !all || main.head !== line.from + all.length) return false;
  view.dispatch({ changes: { from: line.from + before.length, to: main.head }, userEvent: "delete.backward" });
  return true;
}

const remote = Annotation.define<boolean>();
/** Changes from somewhere else. Undo leaves them alone. */
export const absorb = (view: EditorView, next: string) => view.dispatch({ changes: changes(view.state.doc.toString(), next), annotations: [remote.of(true), Transaction.addToHistory.of(false)] });

export function editor(parent: HTMLElement, text: string, { changed, up, idle, visit }: { changed: (text: string, remote: boolean) => void; /** The cursor leaves it at the top. */ up: () => void; /** After a word was put together on the screen's keyboard. */ idle: () => void; visit: (url: string) => void }): EditorView {
  const isLink = (s: string) => /^https?:\/\/\S+$/i.test(s);
  /** The address of a link that is drawn as one. */
  const address = (view: EditorView, e: MouseEvent) => {
    if (!(e.target as Element).closest(".cm-anchor")) return;
    const at = view.posAtCoords(e, false);
    for (let n = syntaxTree(view.state).resolveInner(at, 1) as { name: string; from: number; to: number; parent: any; getChild(t: string): any } | null; n; n = n.parent) {
      if (!["Link", "Image", "URL", "Autolink"].includes(n.name)) continue;
      if (n.name === "URL" && n.parent && ["Link", "Image", "Autolink"].includes(n.parent.name)) continue;
      if (!(e.ctrlKey || e.metaKey) && touches(view.state.field(near), n.from, n.to)) return;
      const url = n.name === "URL" ? n : n.getChild("URL");
      const href = view.state.sliceDoc(url.from, url.to).replace(/^<|>$/g, "");
      return safeLink(/^www\./i.test(href) ? `https://${href}` : /^[^\s/:@]+@[^\s/:]+$/.test(href) ? `mailto:${href}` : href);
    }
  };
  const release = () => view.state.field(near).held && view.dispatch({ effects: hold.of(false) });
  const extensions: Extension[] = [
    near,
    language,
    drawing,
    jump,
    history(),
    EditorView.lineWrapping,
    EditorState.tabSize.of(4),
    placeholder("Write something longer. Markdown works here."),
    EditorView.contentAttributes.of({ "aria-label": "Text", spellcheck: "true", autocorrect: "on", autocapitalize: "sentences", writingsuggestions: "true" }),
    // A window in the background still has its cursor.
    EditorView.focusChangeEffect.of((state, focus) => (focus === state.field(near).focus || (!focus && document.activeElement?.closest(".cm-editor")) ? null : focused.of(focus))),
    keymap.of([
      { key: "Enter", run: (v) => v.state.selection.main.empty && change(v, (a, at) => newline(a, at)) },
      { key: "Backspace", run: (v) => unlist(v) || (v.state.selection.main.empty && change(v, eraseCell)) },
      // A Mac's keyboard may have a Home key too.
      ...[{ key: "Home" }, { mac: "Cmd-ArrowLeft" }].map((k) => ({ ...k, run: (v: EditorView) => home(v, false), shift: (v: EditorView) => home(v, true) })),
      { key: "Tab", run: (v) => change(v, (a, f, t) => indent(a, f, t, false)), shift: (v) => change(v, (a, f, t) => indent(a, f, t, true)) },
      { key: "Mod-b", run: (v) => change(v, (a, f, t) => mark(a, f, t, "**")) },
      { key: "Mod-i", run: (v) => change(v, (a, f, t) => mark(a, f, t, "_")) },
      { key: "Mod-k", run: (v) => change(v, link) },
      { key: "ArrowUp", run: (v) => !v.state.selection.main.head && (up(), true) },
      { key: "Alt-ArrowUp", run: moveLineUp },
      { key: "Alt-ArrowDown", run: moveLineDown },
      ...historyKeymap,
      ...standardKeymap,
    ]),
    EditorView.updateListener.of((u) => u.docChanged && changed(u.state.doc.toString(), u.transactions.every((t) => t.annotation(remote)))),
    EditorView.domEventHandlers({
      mousedown(e, view) {
        if (e.button) return;
        if (address(view, e)) return true; // the click opens it
        view.dispatch({ effects: hold.of(true) });
      },
      click(e, view) {
        const url = address(view, e);
        if (url) visit(url);
        return !!url;
      },
      compositionend: () => void setTimeout(idle),
      /** A link pasted over some words belongs to them. */
      paste(e, view) {
        const url = e.clipboardData?.getData("text/plain").trim() ?? "";
        const { from, to } = view.state.selection.main;
        const chosen = view.state.sliceDoc(from, to);
        return isLink(url) && !!chosen.trim() && !isLink(chosen) && !chosen.includes("\n") && change(view, (a, f, t) => link(a, f, t, url));
      },
    }),
    ViewPlugin.define(() => {
      for (const e of ["mouseup", "dragend", "blur"]) window.addEventListener(e, release);
      return { destroy: () => ["mouseup", "dragend", "blur"].forEach((e) => window.removeEventListener(e, release)) };
    }),
  ];
  const view = new EditorView({ parent, state: EditorState.create({ doc: text, extensions }) });
  return view;
}

export const show = (view: EditorView, from: number, to = from) => {
  view.focus();
  view.dispatch({ selection: { anchor: from, head: to }, effects: EditorView.scrollIntoView(from, { y: "center" }) });
};
/** The keyboard on a screen came up. */
export const keepInSight = (view: EditorView) => view.hasFocus && view.dispatch({ effects: EditorView.scrollIntoView(view.state.selection.main.head, { yMargin: 30 }) });
