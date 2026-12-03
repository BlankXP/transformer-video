import { useRef, useState } from "react";
import type { SubtitleEntry } from "../types";

interface Props {
  subtitles: SubtitleEntry[];
  onSave: (subtitles: SubtitleEntry[]) => void;
  disabled: boolean;
}

const PAGE_SIZE = 100;

function SubtitleEditor({ subtitles, onSave, disabled }: Props) {
  const edits = useRef(new Map<number, string>());
  const [dirty, setDirty] = useState(false);
  const [page, setPage] = useState(0);
  const [pageDraft, setPageDraft] = useState(() => new Map<number, string>());
  const start = page * PAGE_SIZE;
  const pageCount = Math.ceil(subtitles.length / PAGE_SIZE);

  function updateDraft(subtitle: SubtitleEntry, value: string) {
    if (value === subtitle.translated_text) edits.current.delete(subtitle.index);
    else edits.current.set(subtitle.index, value);
    setDirty(edits.current.size > 0);
  }

  function save() {
    onSave(subtitles.map(subtitle => {
      const text = edits.current.get(subtitle.index);
      return text === undefined ? subtitle : { ...subtitle, translated_text: text };
    }));
  }

  function navigate(nextPage: number) {
    const nextStart = nextPage * PAGE_SIZE;
    const draft = new Map<number, string>();
    for (const subtitle of subtitles.slice(nextStart, nextStart + PAGE_SIZE)) {
      const text = edits.current.get(subtitle.index);
      if (text !== undefined) draft.set(subtitle.index, text);
    }
    setPageDraft(draft);
    setPage(nextPage);
  }

  return (
    <div className="bg-white rounded-xl shadow-sm border border-gray-200 p-6 space-y-3">
      <div className="flex items-center justify-between">
        <h3 className="text-sm font-semibold text-gray-700">字幕编辑</h3>
        <button
          type="button"
          onClick={save}
          disabled={disabled || !dirty}
          className="px-3 py-1.5 text-sm bg-blue-600 text-white rounded-lg hover:bg-blue-700 disabled:bg-gray-300 disabled:cursor-not-allowed transition"
        >
          保存修改
        </button>
      </div>
      <div key={page} className="max-h-80 overflow-y-auto space-y-2">
        {subtitles.slice(start, start + PAGE_SIZE).map(subtitle => (
          <SubtitleRow key={subtitle.index} subtitle={subtitle} disabled={disabled}
            initialText={pageDraft.get(subtitle.index) ?? subtitle.translated_text}
            onChange={value => updateDraft(subtitle, value)} />
        ))}
      </div>
      {pageCount > 1 && (
        <nav aria-label="字幕分页" className="flex items-center justify-between text-sm">
          <button type="button" onClick={() => navigate(page - 1)} disabled={page === 0}
            className="text-blue-700 disabled:text-gray-500">上一页</button>
          <span aria-live="polite">第 {page + 1} / {pageCount} 页</span>
          <button type="button" onClick={() => navigate(page + 1)} disabled={page + 1 >= pageCount}
            className="text-blue-700 disabled:text-gray-500">下一页</button>
        </nav>
      )}
    </div>
  );
}

function SubtitleRow({ subtitle, initialText, disabled, onChange }: {
  subtitle: SubtitleEntry;
  initialText: string;
  disabled: boolean;
  onChange: (text: string) => void;
}) {
  const [text, setText] = useState(initialText);
  return (
    <div className="border border-gray-100 rounded-lg p-3 space-y-1.5">
      <div className="flex items-center gap-2 text-xs text-gray-500">
        <span className="font-medium">#{subtitle.index}</span>
        <span>{subtitle.start_time} → {subtitle.end_time}</span>
      </div>
      <p className="text-sm text-gray-700">{subtitle.source_text}</p>
      <textarea
        aria-label={`第 ${subtitle.index} 条译文（${subtitle.start_time} 到 ${subtitle.end_time}）`}
        value={text}
        onChange={event => {
          const value = event.target.value;
          setText(value);
          onChange(value);
        }}
        className="w-full text-sm px-2 py-1 border border-gray-200 rounded focus:ring-1 focus:ring-blue-500 outline-none resize-none"
        rows={2}
        disabled={disabled}
      />
    </div>
  );
}

export default SubtitleEditor;
