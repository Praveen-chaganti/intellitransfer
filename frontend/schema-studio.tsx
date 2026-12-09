import { useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import { api } from './api';
import type { Session } from './api';
import { CatalogStatus, date, Feedback, useAction, useCatalog } from './control';

const types = ['STRING', 'INTEGER', 'DECIMAL', 'BOOLEAN', 'DATE', 'TIME', 'DATETIME', 'OBJECT', 'ARRAY', 'BINARY', 'UNKNOWN'] as const;
const requirements = ['REQUIRED', 'OPTIONAL', 'CONDITIONAL', 'UNKNOWN'] as const;
const sensitivities = ['YES', 'NO', 'REVIEW'] as const;
type DataType = typeof types[number];
type Requirement = typeof requirements[number];
type Sensitivity = typeof sensitivities[number];

type Field = {
  name: string;
  type: DataType;
  description: string | null;
  required: Requirement;
  pii: Sensitivity;
  pci: Sensitivity;
  valueFormat: string | null;
  start: number | null;
  end: number | null;
};

type Layout = {
  name: string;
  selector: string | null;
  description: string | null;
  recordLength: number | null;
  fields: Field[];
};

type Definition = {
  name: string;
  format: string;
  description: string | null;
  sourceReference: string | null;
  layouts: Layout[];
};

type SavedVersion = { id: string; version: number; definition: Definition; createdBy: string; createdAt: string };
type Summary = { id: string; name: string; format: string; version: number; ownerSubject: string; updatedAt: string };
type Active = { entry: Summary; versions: SavedVersion[]; version: number };

const emptyField = (): Field => ({
  name: '', type: 'UNKNOWN', description: '', required: 'UNKNOWN', pii: 'REVIEW', pci: 'REVIEW',
  valueFormat: '', start: null, end: null,
});
const emptyLayout = (name: string): Layout => ({ name, selector: '', description: '', recordLength: null, fields: [emptyField()] });
const emptyDefinition = (): Definition => ({ name: '', format: '', description: '', sourceReference: '', layouts: [emptyLayout('Record')] });

function FieldLabel({ label, children }: { label: string; children: ReactNode }) {
  return <label>{label}{children}</label>;
}

function options(values: readonly string[]) {
  return values.map(value => <option key={value} value={value}>{value[0] + value.slice(1).toLowerCase()}</option>);
}

function FieldEditor({ field, number, onChange, onRemove }: {
  field: Field; number: number; onChange: (change: Partial<Field>) => void; onRemove?: () => void;
}) {
  return <div className="schema-field" role="group" aria-label={field.name || `Field ${number}`}>
    <div className="registry-heading">
      <strong>{field.name || `Field ${number}`}</strong>
      {field.start != null && field.end != null && <small>Positions {field.start}–{field.end}</small>}
      {onRemove && <button type="button" onClick={onRemove}>Remove field</button>}
    </div>
    <div className="form-grid">
      <FieldLabel label="Field name"><input required maxLength={200} value={field.name} onChange={e => onChange({ name: e.target.value })} /></FieldLabel>
      <FieldLabel label="Data type"><select value={field.type} onChange={e => onChange({ type: e.target.value as DataType })}>{options(types)}</select></FieldLabel>
      <FieldLabel label="Required status"><select value={field.required} onChange={e => onChange({ required: e.target.value as Requirement })}>{options(requirements)}</select></FieldLabel>
      <FieldLabel label="PII"><select value={field.pii} onChange={e => onChange({ pii: e.target.value as Sensitivity })}>{options(sensitivities)}</select></FieldLabel>
      <FieldLabel label="PCI"><select value={field.pci} onChange={e => onChange({ pci: e.target.value as Sensitivity })}>{options(sensitivities)}</select></FieldLabel>
      <FieldLabel label="Value format"><input maxLength={400} value={field.valueFormat ?? ''} onChange={e => onChange({ valueFormat: e.target.value })} /></FieldLabel>
      <FieldLabel label="Start position"><input type="number" min={1} max={1000000} value={field.start ?? ''} onChange={e => onChange({ start: e.target.value ? e.target.valueAsNumber : null })} /></FieldLabel>
      <FieldLabel label="End position"><input type="number" min={1} max={1000000} value={field.end ?? ''} onChange={e => onChange({ end: e.target.value ? e.target.valueAsNumber : null })} /></FieldLabel>
    </div>
    <FieldLabel label="Field description"><textarea rows={2} maxLength={2000} value={field.description ?? ''} onChange={e => onChange({ description: e.target.value })} /></FieldLabel>
  </div>;
}

function DefinitionForm({ definition, setDefinition, canEdit, busy, onSave }: {
  definition: Definition; setDefinition: (value: Definition) => void; canEdit: boolean; busy: boolean;
  onSave: (event: FormEvent<HTMLFormElement>) => void;
}) {
  function amendLayout(index: number, changes: Partial<Layout>) {
    setDefinition({ ...definition, layouts: definition.layouts.map((layout, position) => position === index ? { ...layout, ...changes } : layout) });
  }

  return <form onSubmit={onSave} noValidate>
    <fieldset disabled={busy || !canEdit}>
      <div className="form-grid">
        <FieldLabel label="Schema name"><input required maxLength={160} value={definition.name} onChange={e => setDefinition({ ...definition, name: e.target.value })} /></FieldLabel>
        <FieldLabel label="File format"><input required maxLength={100} placeholder="e.g. CSV, ACH, EDI X12" value={definition.format} onChange={e => setDefinition({ ...definition, format: e.target.value })} /></FieldLabel>
      </div>
      <FieldLabel label="Schema description"><textarea rows={2} maxLength={2000} value={definition.description ?? ''} onChange={e => setDefinition({ ...definition, description: e.target.value })} /></FieldLabel>
      <FieldLabel label="Source reference"><input maxLength={1000} placeholder="Standard, document title or URL" value={definition.sourceReference ?? ''} onChange={e => setDefinition({ ...definition, sourceReference: e.target.value })} /></FieldLabel>
      <h3>Record layouts</h3>
      {definition.layouts.map((layout, index) => <details key={index} open={index === 0} className="schema-layout">
        <summary>{layout.name || `Layout ${index + 1}`} · {layout.fields.length} fields</summary>
        <div className="form-grid">
          <FieldLabel label="Layout name"><input required maxLength={160} value={layout.name} onChange={e => amendLayout(index, { name: e.target.value })} /></FieldLabel>
          <FieldLabel label="Record selector"><input maxLength={400} placeholder="e.g. Record type is 6" value={layout.selector ?? ''} onChange={e => amendLayout(index, { selector: e.target.value })} /></FieldLabel>
          <FieldLabel label="Record length"><input type="number" min={1} max={1000000} value={layout.recordLength ?? ''} onChange={e => amendLayout(index, { recordLength: e.target.value ? e.target.valueAsNumber : null })} /></FieldLabel>
        </div>
        <FieldLabel label="Record description"><textarea rows={2} maxLength={2000} value={layout.description ?? ''} onChange={e => amendLayout(index, { description: e.target.value })} /></FieldLabel>
        {layout.fields.map((field, fieldIndex) => <FieldEditor key={fieldIndex} number={fieldIndex + 1} field={field}
          onChange={change => amendLayout(index, { fields: layout.fields.map((item, i) => i === fieldIndex ? { ...item, ...change } : item) })}
          onRemove={canEdit && layout.fields.length > 1 ? () => amendLayout(index, { fields: layout.fields.filter((_, i) => i !== fieldIndex) }) : undefined} />)}
        {canEdit && <div className="actions">
          <button type="button" onClick={() => amendLayout(index, { fields: [...layout.fields, emptyField()] })}>Add field</button>
          {definition.layouts.length > 1 && <button type="button" onClick={() =>
            setDefinition({ ...definition, layouts: definition.layouts.filter((_, i) => i !== index) })}>Remove layout</button>}
        </div>}
      </details>)}
      {canEdit && <div className="actions schema-save">
        <button type="button" onClick={() => setDefinition({ ...definition, layouts: [...definition.layouts, emptyLayout('')] })}>Add record layout</button>
        <button className="primary">Save schema version</button>
      </div>}
    </fieldset>
  </form>;
}

export function SchemaStudio({ identity, aiAvailable }: { identity: Session; aiAvailable: boolean }) {
  const admin = identity.roles.includes('ROLE_ADMIN');
  const editor = admin || identity.roles.includes('ROLE_OWNER');
  const library = useCatalog<Summary[]>('schemas');
  const [definition, setDefinition] = useState<Definition>(emptyDefinition);
  const [active, setActive] = useState<Active | null>(null);
  const [reference, setReference] = useState('');
  const action = useAction();
  const current = active?.versions.find(item => item.version === active.version);
  const canEdit = editor && (!active || (admin || active.entry.ownerSubject === identity.subject) && active.version === active.versions[0].version);

  function openSchema(entry: Summary) {
    void action.run(async () => {
      const versions = await api<SavedVersion[]>(`schemas/${entry.id}/versions`);
      if (!versions.length) throw new Error('This schema has no saved versions.');
      setActive({ entry, versions, version: versions[0].version });
      setDefinition(versions[0].definition);
      setReference('');
    }, 'Schema loaded.');
  }

  function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!canEdit) return;
    const document = active;
    void action.run(async () => {
      const saved = document
        ? await api<SavedVersion>(`schemas/${document.entry.id}/versions`, { baseVersion: document.version, definition })
        : await api<SavedVersion>('schemas', definition);
      const ownerSubject = document?.entry.ownerSubject ?? identity.subject ?? '';
      const entry = { id: saved.id, name: saved.definition.name, format: saved.definition.format,
        version: saved.version, ownerSubject, updatedAt: saved.createdAt };
      setActive({ entry, versions: [saved, ...(document?.versions ?? [])], version: saved.version });
      setDefinition(saved.definition);
      library.reload();
    }, 'Schema version saved.');
  }

  function loadTemplate() {
    void action.run(async () => {
      const template = await api<Definition>('schemas/templates/nacha-ppd-ccd');
      setDefinition(template);
      setActive(null);
      setReference('');
    }, 'ACH template loaded.');
  }

  function suggest() {
    void action.run(async () => {
      const proposal = await api<Definition>('schemas/suggest', {
        name: definition.name.trim(), format: definition.format.trim(), sourceReference: definition.sourceReference, reference: reference.trim(),
      });
      setDefinition(proposal);
      setReference('');
    }, 'Proposal created. Review types, required fields, and data classifications.');
  }

  function loadReference(file?: File) {
    if (!file) return;
    void action.run(async () => {
      if (file.size > 48000) throw new Error('Choose a sanitized text file under 48 KB.');
      const content = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer());
      if (content.length > 12000 || content.includes('\0')) throw new Error('Choose a short text specification or synthetic sample.');
      setReference(content);
    }, 'Reference loaded. Review the text before generating a proposal.');
  }

  return <div className="schema-studio">
    <section>
      <div className="registry-heading"><h2>Schema library</h2>
        {editor && <button disabled={action.busy} onClick={() => { setActive(null); setDefinition(emptyDefinition()); setReference(''); }}>New schema</button>}
      </div>
      <CatalogStatus error={library.error} loading={!library.data} empty={library.data?.length === 0} />
      <div className="schema-list">{library.data?.map(entry => (
        <button key={entry.id} aria-pressed={active?.entry.id === entry.id} type="button" disabled={action.busy} onClick={() => openSchema(entry)}>
          <strong>{entry.name}</strong><small>{entry.format} · v{entry.version}</small>
        </button>
      ))}</div>
    </section>
    {(editor || active) && <section>
      <div className="registry-heading"><h2>{current ? current.definition.name : 'Create a schema'}</h2>
        {current && <a href={`/api/schemas/${current.id}/versions/${current.version}/export`} download>Export version JSON</a>}
      </div>
      {active && <div className="schema-version">
        <FieldLabel label="Version"><select value={active.version} disabled={action.busy} onChange={event => {
          const version = active.versions.find(item => item.version === Number(event.target.value));
          if (version) { setActive({ ...active, version: version.version }); setDefinition(version.definition); }
        }}>
          {active.versions.map(item => <option key={item.version} value={item.version}>Version {item.version} · {date(item.createdAt)}</option>)}
        </select></FieldLabel>
      </div>}
      {editor && !active && <div className="actions">
        <button disabled={action.busy} onClick={loadTemplate}>Use Nacha ACH template</button>
      </div>}
      {canEdit && <details className="schema-reference">
        <summary>Generate a proposal from a reference</summary>
        {aiAvailable ? <>
          <p>Enter a sanitized specification or synthetic sample. Generate sends the text below to the configured model.</p>
          <FieldLabel label="Load a text reference"><input disabled={action.busy} type="file" accept="text/*,.csv,.json,.xml,.ach,.edi,.x12"
            onChange={event => void loadReference(event.target.files?.[0])} /></FieldLabel>
          <FieldLabel label="Sanitized reference"><textarea disabled={action.busy} rows={6} maxLength={12000} value={reference}
            onChange={event => setReference(event.target.value)} /></FieldLabel>
          <button disabled={action.busy || !reference.trim() || !definition.name.trim() || !definition.format.trim()} onClick={suggest}>Generate proposal</button>
        </> : <p>AI generation is unavailable until a model is configured. You can create a schema manually or use the ACH template.</p>}
      </details>}
      <Feedback status={action.status} />
      <DefinitionForm definition={definition} setDefinition={setDefinition} canEdit={canEdit} busy={action.busy} onSave={save} />
    </section>}
  </div>;
}
