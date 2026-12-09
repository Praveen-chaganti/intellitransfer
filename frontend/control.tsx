import { useEffect, useId, useState } from 'react';
import type { FormEvent, ReactNode } from 'react';
import { api, ApiError, errorMessage } from './api';
import type { Draft, Endpoint, Key, Participant, Contract, Route } from './models';
import { endpointLabel, routeDirection, transferDirections } from './models';
import { legacySchema, SchemaReview } from './schema';

export type Settings = { local: boolean; malwareScanning: boolean; ai: boolean; maxBytes: number };
type Status = { text: string; error: boolean };

export function useAction(onDone?: () => void) {
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<Status | null>(null);
  async function run(work: () => Promise<unknown>, message: string) {
    if (busy) return;
    setBusy(true);
    setStatus(null);
    try {
      await work();
      setStatus({ text: message, error: false });
      onDone?.();
    } catch (failure) {
      setStatus({ text: errorMessage(failure), error: true });
    } finally {
      setBusy(false);
    }
  }
  return { busy, status, run };
}

export function Feedback({ status }: { status: Status | null }) {
  return status && <p className={status.error ? 'alert' : 'feedback'} role={status.error ? 'alert' : 'status'}>{status.text}</p>;
}

export function useCatalog<T>(path: string, poll = false, enabled = true, refreshOn?: object) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    if (!enabled) return;
    let current = true;
    let inFlight = false;
    async function refresh() {
      if (inFlight) return;
      inFlight = true;
      try {
        const value = await api<T>(path);
        if (current) { setData(value); setError(''); }
      } catch (failure) {
        if (current) setError(errorMessage(failure));
      } finally {
        inFlight = false;
      }
    }
    void refresh();
    const timer = poll ? window.setInterval(() => void refresh(), 3000) : null;
    return () => { current = false; if (timer !== null) window.clearInterval(timer); };
  }, [path, poll, revision, enabled, refreshOn]);
  return { data, error, reload: () => setRevision(value => value + 1) };
}

function UsingKeys({ label, value, keys, onChange, requiredFor }: {
  label: string; value: string | null; keys: Key[]; onChange: (key: string | null) => void; requiredFor?: string;
}) {
  const hintId = useId();
  const missing = Boolean(requiredFor && !keys.length);
  return <div>
    <label>{label}<select required={Boolean(requiredFor)} value={value ?? ''} aria-describedby={missing ? hintId : undefined}
      onChange={e => onChange(e.target.value || null)}>
      <option value="">{missing ? 'No eligible keys' : requiredFor ? 'Choose key' : 'None'}</option>
      {keys.map(key => <option key={key.id} value={key.id}>{key.name} · {key.state.toLowerCase()}</option>)}
    </select></label>
    {missing && <small id={hintId}>
      Register a key for {requiredFor} in File setup → Connections → PGP keys.
    </small>}
  </div>;
}

const destinationTypes: Participant['type'][] = ['Internal', 'External'];

export function DestinationOptions({ endpoints }: { endpoints: Endpoint[] }) {
  return <>{destinationTypes.map(type => {
    const group = endpoints.filter(endpoint => endpoint.type === type);
    return group.length > 0 && <optgroup label={`${type} destinations`} key={type}>
      {group.map(endpoint => <option key={endpoint.id} value={endpoint.id}>{endpointLabel(endpoint)}</option>)}
    </optgroup>;
  })}</>;
}

const defaultFilenamePattern = '{id}-{filename}';
const filenameExample: Record<string, string> = {
  filename: 'payments.ach', basename: 'payments', date: '20260131', timestamp: '20260131T143025123Z',
  id: '26e74b5e-1e5f-4a1f-8a98-c3e2436bc719',
};

function exampleFilename(pattern: string | null | undefined, encrypted: boolean) {
  const resolved = (pattern?.trim() || defaultFilenamePattern)
    .replace(/\{(filename|basename|date|timestamp|id)\}/g, (_, token: string) => filenameExample[token]);
  const name = resolved + (encrypted ? '.pgp' : '');
  return /^[A-Za-z0-9][A-Za-z0-9._-]{0,239}$/.test(name) && !name.includes('..') ? name : null;
}

function EndpointAddresses({ endpoint }: { endpoint: Endpoint }) {
  return <dl className="endpoint-addresses">
    <dt>Production</dt><dd><code>{endpoint.address}</code></dd>
    <dt>Isolated test</dt><dd><code>{endpoint.testAddress}</code></dd>
  </dl>;
}

function InboundAddress({ id, source, filename, interval }: {
  id: string; source?: Endpoint; filename?: string | null; interval?: number | null;
}) {
  return <dl className="endpoint-addresses">
    <dt>HTTPS push</dt><dd><code>{window.location.origin}/api/ingest/{id}</code></dd>
    {source && <>
      <dt>Pull from {source.name}</dt>
      <dd><code>{source.address}{filename ? `/${filename}` : ''}</code></dd>
      <dt>Pull schedule</dt><dd>{interval ? `Every ${interval} minutes` : 'Manual pull'}</dd>
    </>}
  </dl>;
}

function Configure({ draft, previous, source, endpoints, keys, onRefreshKeys, onSave, busy }: {
  draft: Draft; previous: Contract | null; source: Participant; endpoints: Endpoint[]; keys: Key[];
  onRefreshKeys: () => void; onSave: (config: Omit<Contract, 'registrationId' | 'version' | 'publishedAt'>) => void;
  busy: boolean;
}) {
  const usableKeys = keys.filter(key => key.state !== 'REVOKED' && Date.parse(key.expiresAt) > Date.now());
  const eligibleKey = (keyId?: string | null) => usableKeys.find(key => key.id === keyId)?.id ?? null;
  const [schema, setSchema] = useState(draft.candidateSchema ?? legacySchema(draft.fields));
  const [purpose, setPurpose] = useState(previous?.businessPurpose ?? '');
  const [days, setDays] = useState(previous?.retentionDays ?? 30);
  const [endpoint, setEndpoint] = useState(() => {
    const id = previous?.sourceEndpoint;
    return id && endpoints.some(item => item.id === id) && !draft.destinationEndpointIds?.includes(id) ? id : '';
  });
  const [sourceName, setSourceName] = useState(previous?.sourceName ?? '');
  const [interval, setInterval] = useState(previous?.intervalMinutes?.toString() ?? '');
  const [inboundKey, setInboundKey] = useState(() => eligibleKey(previous?.inboundKey));
  const [senderKey, setSenderKey] = useState(() => inboundKey ? eligibleKey(previous?.senderKey) : null);
  const [deny, setDeny] = useState(previous?.denySensitive ?? true);
  const [routes, setRoutes] = useState<Route[]>(() =>
    (draft.destinationEndpointIds?.length ? draft.destinationEndpointIds : ['']).map(endpointId => {
      const prior = previous?.routes.find(route => route.endpointId === endpointId);
      const encryptionKey = eligibleKey(prior?.encryptionKey);
      const signingKey = encryptionKey ? eligibleKey(prior?.signingKey) : null;
      return { endpointId, encryptionKey, signingKey, filenamePattern: prior?.filenamePattern };
    }));
  const inboundKeys = usableKeys.filter(key => key.participantId === source.id && key.purpose === 'INBOUND');
  const destinationType = draft.direction && transferDirections[draft.direction].to;
  const destinationEndpoints = endpoints.filter(item => !destinationType || item.type === destinationType);
  const deliveries = routes.map(route => {
    const target = destinationEndpoints.find(item => item.id === route.endpointId);
    const recipientKeys = usableKeys.filter(key => key.participantId === target?.participantId && key.purpose === 'OUTBOUND');
    const example = exampleFilename(route.filenamePattern, Boolean(route.encryptionKey) || target?.type === 'External');
    return { route, target, recipientKeys, example };
  });
  const missingKeys = (source.type === 'External' && !inboundKeys.length)
    || deliveries.some(({ target, recipientKeys }) => target?.type === 'External' && !recipientKeys.length);
  const invalidNames = deliveries.some(({ target, example }) => target && !example);
  const sourceEndpoint = endpoints.find(item => item.id === endpoint);
  const pullEndpoints = endpoints.filter(item => item.participantId === source.id
    && !routes.some(route => route.endpointId === item.id));

  function amend(index: number, data: Partial<Route>) {
    setRoutes(previous => previous.map((route, i) => i === index ? { ...route, ...data } : route));
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    onSave({ schema, businessPurpose: purpose, retentionDays: days, sourceEndpoint: endpoint || null,
      sourceName: endpoint ? sourceName : null, intervalMinutes: endpoint && interval ? Number(interval) : null,
      inboundKey, senderKey, denySensitive: deny, routes });
  }

  return <form onSubmit={submit}>
    <fieldset disabled={busy}>
      <fieldset className="form-block">
        <legend>Inbound · Receive files</legend>
        <div className="form-grid">
        <label>Intake mode<select value={endpoint} onChange={e => setEndpoint(e.target.value)}>
          <option value="">HTTPS push only</option>
          {pullEndpoints.map(e => <option key={e.id} value={e.id}>Push + pull from {e.name}</option>)}
        </select></label>
        {endpoint && <><label>Source filename<input required value={sourceName} onChange={e => setSourceName(e.target.value)} /></label>
          <label>Pull interval in minutes<input type="number" min={5} max={525600} value={interval} onChange={e => setInterval(e.target.value)} /></label></>}
        <UsingKeys label="Inbound OpenPGP key" requiredFor={source.type === 'External' ? source.name : undefined} value={inboundKey}
          onChange={key => { setInboundKey(key); if (!key) setSenderKey(null); }}
          keys={inboundKeys} />
        {inboundKey && <UsingKeys label="Verify sender signature" value={senderKey} onChange={setSenderKey}
          keys={usableKeys.filter(key => key.participantId === source.id && key.purpose === 'VERIFY')} />}
        </div>
        {!pullEndpoints.length && <small>To pull files, register a source endpoint for {source.name} in Connections.</small>}
        <InboundAddress id={draft.id} source={sourceEndpoint} filename={sourceName} interval={Number(interval) || null} />
      </fieldset>
      <fieldset className="form-block">
        <legend>Outbound · Deliver files</legend>
        {deliveries.map(({ route, target, recipientKeys, example }, i) =>
          <div className="route-row" key={i}>
            <label>Destination {i + 1}<select value={route.endpointId} required onChange={e => amend(i, { endpointId: e.target.value, encryptionKey: null, signingKey: null, filenamePattern: null })}>
              <option value="">Choose endpoint</option>
              <DestinationOptions endpoints={destinationEndpoints.filter(item => item.id !== endpoint
                && !routes.some((other, index) => index !== i && other.endpointId === item.id))} />
            </select></label>
            {target && <UsingKeys label="Recipient PGP key"
              requiredFor={target.type === 'External' ? target.participantName || target.name : undefined} value={route.encryptionKey}
              onChange={key => amend(i, { encryptionKey: key, ...(key ? {} : { signingKey: null }) })}
              keys={recipientKeys} />}
            {route.encryptionKey && <UsingKeys label="Sign as source" value={route.signingKey} onChange={key => amend(i, { signingKey: key })}
              keys={usableKeys.filter(key => key.participantId === source.id && key.purpose === 'SIGN')} />}
            {routes.length > 1 && <button type="button" aria-label={`Remove route ${i + 1}`}
              onClick={() => setRoutes(routes.filter((_, index) => i !== index))}>Remove</button>}
            {target && <small className="route-note">{routeDirection(source.type, target.type)}
              {target.type === 'External' && ' · Recipient PGP key and approval required'}
            </small>}
            {target && <div className="route-note">
              <EndpointAddresses endpoint={target} />
              <label>Destination filename pattern<input value={route.filenamePattern ?? ''} maxLength={240}
                placeholder={defaultFilenamePattern} onChange={e => amend(i, { filenamePattern: e.target.value })} /></label>
              <small>Use a fixed name or tokens <code>{'{filename} {basename} {date} {timestamp} {id}'}</code>. Dates and timestamps use UTC. Use <code>{'{id}'}</code> for a unique name.</small>
              <p className="filename-preview">{example ? <>Example <code>{example}</code></>
                : 'Enter a filename without spaces, paths, consecutive dots, or unknown tokens.'}</p>
            </div>}
          </div>
        )}
        <button type="button" disabled={routes.length >= Math.min(32, destinationEndpoints.filter(item => item.id !== endpoint).length)
          || routes.some(route => !route.endpointId)}
          onClick={() => setRoutes([...routes, { endpointId: '', encryptionKey: null, signingKey: null }])}>Add route</button>
      </fieldset>
      <fieldset className="form-block">
        <legend>Schema &amp; validation</legend>
        <SchemaReview schema={schema} onChange={setSchema} />
        <div className="form-grid">
          <label>Business purpose<input required maxLength={500} value={purpose} onChange={e => setPurpose(e.target.value)} /></label>
          <label>Retention days<input type="number" required min={1} max={3650} value={days} onChange={e => setDays(e.target.valueAsNumber)} /></label>
        </div>
        <label className="checkbox"><input type="checkbox" checked={deny} onChange={e => setDeny(e.target.checked)} />Block classified sensitive fields on external routes</label>
      </fieldset>
      <div className="actions">
        <button type="submit" className="primary" disabled={missingKeys || invalidNames}>Approve schema and save contract</button>
        {missingKeys && <button type="button" onClick={onRefreshKeys}>Refresh keys</button>}
      </div>
    </fieldset>
  </form>;
}

function RoutingDetails({ contract, source, endpoints }: { contract: Contract; source?: Participant; endpoints: Endpoint[] }) {
  return <div className="routing-grid">
    <div className="routing-step">
      <h3>Inbound · Receive files</h3>
      {source && <p>{source.name} · {source.type}</p>}
      <InboundAddress id={contract.registrationId} source={endpoints.find(item => item.id === contract.sourceEndpoint)}
        filename={contract.sourceName} interval={contract.intervalMinutes} />
    </div>
    <div className="routing-step">
      <h3>Outbound · Deliver files</h3>
      {contract.routes.map(route => {
        const target = endpoints.find(item => item.id === route.endpointId);
        return <div key={route.endpointId} className="routing-destination">
          <strong>{target ? endpointLabel(target) : 'Destination details unavailable'}</strong>
          <p>{target && `${routeDirection(source?.type, target.type)} · `}{route.approvedBy ? 'Approved' : 'Awaiting approval'}</p>
          {target && <EndpointAddresses endpoint={target} />}
          <dl className="endpoint-addresses">
            <dt>Filename pattern</dt><dd><code>{route.filenamePattern ?? defaultFilenamePattern}</code></dd>
            <dt>Example filename</dt><dd><code>{exampleFilename(route.filenamePattern, Boolean(route.encryptionKey))}</code></dd>
          </dl>
        </div>;
      })}
    </div>
  </div>;
}

export function ActiveRouting({ draft, source }: { draft: Draft; source?: Participant }) {
  const contract = useCatalog<Contract>(`drafts/${draft.id}/versions/${draft.activeVersion}/contract`);
  const endpoints = useCatalog<Endpoint[]>('endpoints');
  return <>
    <CatalogStatus error={contract.error || endpoints.error} loading={!contract.data || !endpoints.data} empty={false} />
    {contract.data && endpoints.data && <RoutingDetails contract={contract.data} source={source} endpoints={endpoints.data} />}
  </>;
}

export function ContractPanel({ draft, participants, editable, onChange, onTests }: {
  draft: Draft; participants: Participant[]; editable: boolean; onChange: () => void; onTests: () => void;
}) {
  const root = `drafts/${draft.id}/versions/${draft.version}`;
  const state = useCatalog<Contract>(`${root}/contract`, false, true, draft);
  const endpoints = useCatalog<Endpoint[]>('endpoints');
  const keys = useCatalog<Key[]>('keys');
  const [challenge, setChallenge] = useState<{ id: string; filename: string; payload: string } | null>(null);
  const action = useAction(() => { state.reload(); onChange(); });
  const source = participants.find(item => item.id === draft.participantId);
  const contract = state.data;
  const unconfigured = !contract && state.error.startsWith('Resource was not found');
  const loadPrevious = unconfigured && editable && draft.version > 1;
  const previous = useCatalog<Contract>(`drafts/${draft.id}/versions/${draft.version - 1}/contract`, false, loadPrevious);
  const waitingForPrevious = loadPrevious && !previous.data && !previous.error;
  const error = endpoints.error || keys.error || (unconfigured ? '' : state.error);

  async function activate() {
    try {
      await api(`${root}/publish`, {});
    } catch (failure) {
      if (failure instanceof ApiError && failure.status === 409) onChange();
      throw failure;
    }
  }

  return <div className="contract-panel">
    {error && <p role="alert" className="alert">{error}</p>}
    {unconfigured && !error && !waitingForPrevious && editable && source && endpoints.data && keys.data &&
      <Configure draft={draft} previous={previous.data} source={source} endpoints={endpoints.data} keys={keys.data} busy={action.busy} onRefreshKeys={keys.reload}
        onSave={config => void action.run(() => api(`${root}/contract`, config), 'Contract saved. Run an isolated test before activating.')} />}
    {((!contract && !state.error) || waitingForPrevious || (contract && !endpoints.data && !endpoints.error)) &&
      <p role="status">Loading transfer setup…</p>}
    {unconfigured && !editable && <p>Transfer setup is pending.</p>}
    {contract && <>
      {endpoints.data && <RoutingDetails contract={contract} source={source} endpoints={endpoints.data} />}
      <details className="routing-validation"><summary>Schema &amp; validation</summary>
        <p>{contract.businessPurpose} · {contract.schema.format} · {contract.retentionDays} days retention</p>
        <p>Fields {contract.schema.fields.map(field => field.name).join(', ')}</p>
        {contract.inboundKey && <p>Inbound OpenPGP decryption required.</p>}
        {contract.denySensitive && <p>Classified sensitive fields are blocked on external routes.</p>}
      </details>
      {editable && <div className="actions">
        <button disabled={action.busy} onClick={() => void action.run(() => api(`${root}/test`, {}), 'Synthetic delivery queued in Tests & approvals.')}>Run isolated test</button>
        {contract.inboundKey && <button disabled={action.busy} onClick={() => void action.run(async () =>
          setChallenge(await api(`${root}/challenge`, {})), 'Challenge issued for one hour.')}>Issue inbound challenge</button>}
        <button onClick={onTests}>Tests &amp; approvals</button>
        {!contract.publishedAt && draft.activeVersion !== draft.version && <button className="primary" disabled={action.busy}
          onClick={() => void action.run(activate, 'Contract activated.')}>Activate version</button>}
        {draft.activeVersion != null && <button disabled={action.busy}
          onClick={() => void action.run(() => api(`drafts/${draft.id}/pause`, {}), 'New intake paused.')}>Pause intake</button>}
        {contract.publishedAt && draft.activeVersion == null && <button disabled={action.busy}
          onClick={() => void action.run(() => api(`${root}/resume`, {}), 'Intake resumed.')}>Resume intake</button>}
      </div>}
      {challenge && <>
        <p>Challenge ID <code>{challenge.id}</code></p>
        <a download={challenge.filename} href={`data:application/octet-stream;base64,${challenge.payload}`}>Download synthetic challenge</a>
        <p className="muted">Give the file and ID to the source owner. The source submits the encrypted challenge under Tests &amp; approvals.</p>
      </>}
    </>}
    <Feedback status={action.status} />
  </div>;
}

function Field({ name, children }: { name: string; children: ReactNode }) { return <label>{name}{children}</label>; }

export function Endpoints({ ownerList, admin, local }: { ownerList: Participant[]; admin: boolean; local: boolean }) {
  const endpoints = useCatalog<Endpoint[]>('endpoints');
  const action = useAction(endpoints.reload);
  const [protocol, setProtocol] = useState(local ? 'LOCAL' : 'S3');

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const input = Object.fromEntries(new FormData(form));
    void action.run(async () => {
      await api('endpoints', input);
      form.reset();
      setProtocol(local ? 'LOCAL' : 'S3');
    }, 'Endpoint registered.');
  }

  return <>
    {admin && <section><h2>Register endpoint</h2><form onSubmit={submit}>
      <fieldset disabled={action.busy}>
        <div className="form-grid">
          <Field name="Endpoint name"><input required name="name" /></Field>
          <Field name="Participant"><select required name="participantId"><option value="">Choose participant</option>
            {ownerList.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></Field>
          <Field name="Protocol"><select name="protocol" value={protocol} onChange={e => setProtocol(e.target.value)}>
            {(local ? ['LOCAL', 'HTTPS', 'SFTP', 'S3'] : ['HTTPS', 'SFTP', 'S3']).map(item => <option key={item}>{item}</option>)}</select></Field>
          <Field name="Production address"><input name="address" required placeholder={`${protocol.toLowerCase()}://team/live`} /></Field>
          <Field name="Isolated test address"><input name="testAddress" required placeholder={`${protocol.toLowerCase()}://team/test`} /></Field>
          {protocol !== 'LOCAL' && <Field name="Credential reference"><input name="credentialRef" required={protocol === 'SFTP'} placeholder="aws:intellitransfer/team" /></Field>}
          {protocol === 'SFTP' && <Field name="SSH host fingerprint"><input name="hostFingerprint" required placeholder="SHA256:…" /></Field>}
        </div>
        <button className="primary">Save endpoint</button>
      </fieldset>
    </form><Feedback status={action.status} /></section>}
    <section><h2>Registered endpoints</h2><CatalogStatus error={endpoints.error} loading={!endpoints.data} empty={endpoints.data?.length === 0} />
      {endpoints.data?.map(endpoint => <article key={endpoint.id}>
        <strong>{endpointLabel(endpoint)}</strong> · {endpoint.type}
        <EndpointAddresses endpoint={endpoint} />
      </article>)}
    </section>
  </>;
}

export function KeyManagement({ participants, admin, editable }: { participants: Participant[]; admin: boolean; editable: boolean }) {
  const keys = useCatalog<Key[]>('keys');
  const action = useAction(keys.reload);
  const [purpose, setPurpose] = useState('OUTBOUND');

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    const input = Object.fromEntries(new FormData(form));
    const expiresAt = input.expiration ? new Date(String(input.expiration) + 'T23:59:59Z').toISOString() : null;
    void action.run(async () => { await api('keys', { ...input, expiresAt }); form.reset(); setPurpose('OUTBOUND'); }, 'Candidate key registered.');
  }

  return <>
    {editable && <section><h2>Register public certificate</h2><form onSubmit={submit}>
      <fieldset disabled={action.busy}>
        <div className="form-grid">
          <Field name="Key name"><input name="name" required /></Field>
          <Field name="Participant"><select name="participantId" required><option value="">Choose participant</option>
            {participants.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></Field>
          <Field name="Purpose"><select name="purpose" value={purpose} onChange={e => setPurpose(e.target.value)}>
            <option value="OUTBOUND">Encrypt for recipient</option><option value="VERIFY">Verify source signature</option>
            {admin && <><option value="INBOUND">Decrypt inbound files</option><option value="SIGN">Sign outbound files</option></>}
          </select></Field>
          <Field name="Verified fingerprint"><input name="fingerprint" required autoComplete="off" /></Field>
          <Field name="Policy expiration (UTC)"><input type="date" name="expiration" /></Field>
          {['INBOUND', 'SIGN'].includes(purpose) && <Field name="Private key secret reference"><input name="privateRef" required /></Field>}
        </div>
        <Field name="Armored public certificate"><textarea name="certificate" rows={5} required /></Field>
        <button className="primary">Register candidate key</button>
      </fieldset>
    </form></section>}
    <section><h2>Key inventory</h2><Feedback status={action.status} />
      <CatalogStatus error={keys.error} loading={!keys.data} empty={keys.data?.length === 0} />
      {keys.data?.map(key => {
        const canManage = editable && participants.some(participant => participant.id === key.participantId);
        return <article key={key.id}><h3>{key.name} <small>{key.purpose} · {key.state}</small></h3>
          <p className="key-fingerprint">{key.fingerprint}</p><p>Expires {date(key.expiresAt)}</p>
          {canManage && <div className="actions">
            <a href={`/api/keys/${key.id}/certificate`} download={`${key.fingerprint}.asc`}>Download public certificate</a>
            {key.state === 'CANDIDATE' && <button disabled={action.busy}
              onClick={() => void action.run(() => api(`keys/${key.id}/activate`, {}), 'Key activated. Previous key is retiring.')}>Activate tested key</button>}
            {key.state !== 'REVOKED' && <details><summary>Revoke key</summary>
              <p>Routes using this key will stop delivering until a tested replacement is activated.</p>
              <button disabled={action.busy} onClick={() => void action.run(() => api(`keys/${key.id}/revoke`, {}), 'Key revoked.')}>Confirm revocation</button>
            </details>}
          </div>}
        </article>;
      })}
    </section>
  </>;
}

export function CatalogStatus({ error, loading, empty }: { error: string; loading: boolean; empty: boolean }) {
  if (error) return <p role="alert" className="alert">{error}</p>;
  if (loading) return <p role="status">Loading…</p>;
  return empty ? <p className="muted">No records yet.</p> : null;
}

export function date(value: string) {
  return new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value));
}
