import { useRef, useState } from 'react';
import { api, errorMessage } from './api';

export type Format = 'CSV' | 'JSON' | 'XML' | 'FIXED';
type FieldType = 'STRING' | 'INTEGER' | 'DECIMAL' | 'BOOLEAN' | 'DATE';
type Classification = 'GENERAL' | 'IDENTIFIER' | 'FINANCIAL' | 'SENSITIVE';
export type Field = { name: string; type: FieldType; required: boolean; width: number | null; classification: Classification };
export type Schema = { format: Format; delimiter: string | null; recordElement: string | null; fields: Field[] };

const formats: Format[] = ['CSV', 'JSON', 'XML', 'FIXED'];
const types: FieldType[] = ['STRING', 'INTEGER', 'DECIMAL', 'BOOLEAN', 'DATE'];
const classifications: Classification[] = ['GENERAL', 'IDENTIFIER', 'FINANCIAL', 'SENSITIVE'];

export function SchemaSample({ value, onChange, onReading }: {
  value: Schema | null;
  onChange: (value: Schema | null) => void;
  onReading?: (reading: boolean) => void;
}) {
  const [format, setFormat] = useState<Format | ''>('');
  const [widths, setWidths] = useState('');
  const [useAi, setUseAi] = useState(false);
  const [error, setError] = useState('');
  const [message, setMessage] = useState('');
  const generation = useRef(0);

  async function selectSample(file?: File) {
    if (!file) return;
    const read = ++generation.current;
    setError('');
    setMessage('Analyzing sample…');
    onReading?.(true);
    try {
      if (file.size > 262144) throw new Error('Use a sanitized sample under 256 KiB.');
      const result = await api<{ schema: Schema; aiUsed: boolean }>('schema/infer', {
        sample: await file.text(),
        format: format || null,
        widths: format === 'FIXED' ? widths.split(',').map(width => Number(width.trim())) : null,
        useAi,
      });
      if (generation.current !== read) return;
      onChange(result.schema);
      setMessage(result.aiUsed ? 'Analysis includes AI classification.' : 'Analysis completed using the schema parser.');
    } catch (failure) {
      if (generation.current !== read) return;
      setError(errorMessage(failure));
      setMessage('');
    } finally {
      if (generation.current === read) onReading?.(false);
    }
  }

  return <div className="form-block">
    <label>Sample format
      <select value={format} onChange={e => setFormat(e.target.value as Format | '')}>
        <option value="">Detect format</option>
        {formats.map(item => <option key={item} value={item}>{item === 'FIXED' ? 'Fixed width' : item}</option>)}
      </select>
    </label>
    {format === 'FIXED' && <label>Column widths, separated by commas<input value={widths} onChange={e => setWidths(e.target.value)} /></label>}
    <label className="checkbox"><input type="checkbox" checked={useAi} onChange={e => setUseAi(e.target.checked)} />
      Ask the configured AI model to classify field names and types
    </label>
    <label>Sanitized sample file<input type="file" accept=".csv,.tsv,.json,.xml,.txt"
      onChange={e => void selectSample(e.target.files?.[0])} /></label>
    {message && <p className="muted" role="status">{message}</p>}
    {error && <p className="alert" role="alert">{error}</p>}
    {value && <ul className="chips" aria-label="Discovered fields">{value.fields.map(field =>
      <li key={field.name}>{field.name} · {field.type.toLowerCase()}</li>
    )}</ul>}
  </div>;
}

export function SchemaReview({ schema, onChange }: { schema: Schema; onChange: (value: Schema) => void }) {
  function amend(index: number, change: Partial<Field>) {
    onChange({ ...schema, fields: schema.fields.map((field, position) => position === index ? { ...field, ...change } : field) });
  }

  return <fieldset className="form-block">
    <legend>Schema review</legend>
    {schema.format === 'CSV' && <label>Delimiter<select value={schema.delimiter ?? ','}
      onChange={e => onChange({ ...schema, delimiter: e.target.value })}>
      <option value=",">Comma</option><option value=";">Semicolon</option><option value="\t">Tab</option><option value="|">Pipe</option>
    </select></label>}
    {schema.format === 'XML' && <label>Record element<input value={schema.recordElement ?? ''}
      onChange={e => onChange({ ...schema, recordElement: e.target.value })} required /></label>}
    <div className="table-scroll"><table>
      <thead><tr><th>Field</th><th>Type</th><th>Classification</th><th>Required</th>{schema.format === 'FIXED' && <th>Width</th>}</tr></thead>
      <tbody>{schema.fields.map((field, index) => <tr key={index}>
        <td><input aria-label={`Field ${index + 1}`} value={field.name} required onChange={e => amend(index, { name: e.target.value })} /></td>
        <td><select aria-label={`Type for field ${index + 1}`} value={field.type} onChange={e => amend(index, { type: e.target.value as FieldType })}>
          {types.map(type => <option key={type}>{type}</option>)}
        </select></td>
        <td><select aria-label={`Classification for field ${index + 1}`} value={field.classification}
          onChange={e => amend(index, { classification: e.target.value as Classification })}>
          {classifications.map(value => <option key={value}>{value}</option>)}
        </select></td>
        <td><input type="checkbox" aria-label={`Require field ${index + 1}`} checked={field.required}
          onChange={e => amend(index, { required: e.target.checked })} /></td>
        {schema.format === 'FIXED' && <td><input type="number" aria-label={`Width for field ${index + 1}`} min={1} max={4096}
          value={field.width ?? ''} required onChange={e => amend(index, { width: e.target.valueAsNumber })} /></td>}
      </tr>)}</tbody>
    </table></div>
  </fieldset>;
}

export function legacySchema(fields: string[]): Schema {
  return {
    format: 'CSV',
    delimiter: ',',
    recordElement: null,
    fields: fields.map(name => ({ name, type: 'STRING', required: true, width: null, classification: 'GENERAL' })),
  };
}
