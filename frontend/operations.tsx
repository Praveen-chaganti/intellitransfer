import { useState } from 'react';
import { api, upload } from './api';
import { CatalogStatus, date, Feedback, useAction, useCatalog } from './control';
import type { Contract, Draft } from './models';

type Delivery = { id: string; endpointName: string; objectName: string; state: string; attempt: number;
  error: string | null; acknowledgedAt: string | null };
export type Run = { id: string; registrationId: string; version: number; mode: 'TEST' | 'LIVE'; filename: string;
  state: string; sha256: string; issue: string | null; createdAt: string; deliveries: Delivery[] };
type Approval = { registrationId: string; version: number; endpointId: string; registrationName: string; endpointName: string };
type Receipt = { id: string; endpointName: string; objectName: string; deliveredAt: string };
type Notice = { id: string; createdAt: string; readAt: string | null; message: string };
type AuditRecord = { id: number; at: string; actor: string; action: string; entity: string; detail: string };

function label(state: string) {
  return state.toLowerCase().replaceAll('_', ' ').replace(/^./, character => character.toUpperCase());
}

function runState(run: Run) {
  if (run.state === 'QUARANTINED') return 'Quarantined';
  if (run.deliveries.every(item => item.state === 'DELIVERED')) return 'Delivered';
  if (run.deliveries.some(item => item.state === 'DEAD_LETTER' || item.state === 'RECONCILE')) return 'Needs attention';
  return 'In progress';
}

function RunList({ test, actionable, refresh }: { test: boolean; actionable: boolean; refresh: number }) {
  const runs = useCatalog<Run[]>(`transfers?test=${test}&refresh=${refresh}`, true);
  const action = useAction(runs.reload);
  return <section><h2>{test ? 'Synthetic test history' : 'Transfer activity'}</h2>
    <Feedback status={action.status} />
    <CatalogStatus error={runs.error} loading={!runs.data} empty={runs.data?.length === 0} />
    {runs.data?.map(run => <article key={run.id}>
      <div className="registry-heading"><h3>{run.filename}</h3><span className="status-pill">{runState(run)}</span></div>
      <small>{date(run.createdAt)} · Version {run.version}</small>
      {run.issue && <p role="status" className="alert">{run.issue}</p>}
      {run.deliveries.length > 0 && <div className="table-scroll"><table>
        <thead><tr><th>Destination</th><th>Status</th><th>Attempts</th><th>Receipt</th>{actionable && <th>Action</th>}</tr></thead>
        <tbody>{run.deliveries.map(item => <tr key={item.id}>
          <td>{item.endpointName}<small className="object-name">{item.objectName}</small></td>
          <td>{label(item.state)}{item.error && <small className="object-name">{item.error}</small>}</td>
          <td>{item.attempt}</td>
          <td>{item.acknowledgedAt ? 'Partner acknowledged' : item.state === 'DELIVERED' ? 'Transport confirmed' : 'Pending'}</td>
          {actionable && <td>
            {item.state === 'DEAD_LETTER' && <button disabled={action.busy}
              onClick={() => void action.run(() => api(`delivery/${item.id}/replay`, {}), 'Retry scheduled.')}>Replay failed route</button>}
            {item.state === 'RECONCILE' && <button disabled={action.busy}
              onClick={() => void action.run(() => api(`delivery/${item.id}/reconcile`, {}), 'Remote receipt checked.')}>Reconcile</button>}
          </td>}
        </tr>)}</tbody>
      </table></div>}
      <details><summary>Transfer details</summary><p>Run <code>{run.id}</code></p><p>SHA-256 <code>{run.sha256}</code></p></details>
    </article>)}
  </section>;
}

export function TransferScreen({ drafts, canSubmit, canReplay }: { drafts: Draft[]; canSubmit: boolean; canReplay: boolean }) {
  const [id, setId] = useState('');
  const [file, setFile] = useState<File>();
  const [refresh, setRefresh] = useState(0);
  const action = useAction(() => setRefresh(value => value + 1));
  const active = drafts.filter(draft => draft.activeVersion != null);
  const selected = active.find(draft => draft.id === id);
  const contract = useCatalog<Contract>(
    `drafts/${id}/versions/${selected?.activeVersion}/contract`, false, canSubmit && Boolean(selected));
  const canPull = contract.data?.registrationId === id
    && contract.data.version === selected?.activeVersion && Boolean(contract.data.sourceEndpoint);

  async function push() {
    if (id && file) {
      await upload(`ingest/${id}`, file, file.name);
      setFile(undefined);
    }
  }

  return <>
    {canSubmit && <section><h2>Submit a live file</h2>
      <fieldset disabled={action.busy}>
        <label>Active registration<select value={id} onChange={e => setId(e.target.value)}>
          <option value="">Choose registration</option>
          {active.map(draft => <option key={draft.id} value={draft.id}>{draft.name} · Version {draft.activeVersion}</option>)}
        </select></label>
        <label>Payload<input type="file" key={refresh} onChange={e => setFile(e.target.files?.[0])} /></label>
        <div className="actions">
          <button disabled={!selected || !file} className="primary" onClick={() => void action.run(push, 'Intake completed. Review the result below.')}>Submit file</button>
          {canPull && <button onClick={() => void action.run(() => api(`drafts/${id}/pull`, {}), 'Pull completed. Review the result below.')}>Pull now</button>}
        </div>
      </fieldset>
      <Feedback status={action.status} />
    </section>}
    <RunList test={false} actionable={canReplay} refresh={refresh} />
  </>;
}

export function TestCenter({ editable, canReplay }: { editable: boolean; canReplay: boolean }) {
  const review = useCatalog<Approval[]>('route-approvals', true, editable);
  const receipts = useCatalog<Receipt[]>('test-receipts', true, editable);
  const action = useAction(() => { if (editable) review.reload(); receipts.reload(); });
  const [challenge, setChallenge] = useState('');
  const [file, setFile] = useState<File>();
  const [digests, setDigests] = useState<Record<string, string>>({});
  const [refresh, setRefresh] = useState(0);

  return <>
    {editable && <section><h2>Route approvals</h2>
      <CatalogStatus error={review.error} loading={!review.data} empty={review.data?.length === 0} />
      {review.data?.map(item => <article key={`${item.registrationId}/${item.version}/${item.endpointId}`}>
        <div className="registry-heading"><p>{item.registrationName} · {item.endpointName} · Version {item.version}</p>
          <button disabled={action.busy} onClick={() => void action.run(() =>
            api(`drafts/${item.registrationId}/versions/${item.version}/approve/${item.endpointId}`, {}), 'Route approved.')}>Approve route</button>
        </div>
      </article>)}
    </section>}
    {editable && <>
      <section><h2>Encrypted inbound challenge</h2>
        <p className="muted">Submit only the encrypted synthetic file issued for this challenge.</p>
        <label>Challenge ID<input value={challenge} onChange={e => setChallenge(e.target.value.trim())} /></label>
        <label>Encrypted synthetic file<input type="file" onChange={e => setFile(e.target.files?.[0])} /></label>
        <button className="primary" disabled={!challenge || !file || action.busy} onClick={() => {
          if (file) void action.run(async () => { await upload(`test-intake/${encodeURIComponent(challenge)}`, file); setRefresh(value => value + 1); }, 'Challenge accepted.');
        }}>Submit challenge</button>
        <Feedback status={action.status} />
      </section>
      <section><h2>Destination acknowledgments</h2>
        <CatalogStatus error={receipts.error} loading={!receipts.data} empty={receipts.data?.length === 0} />
        {receipts.data?.map(item => <article key={item.id}>
          <p>{item.endpointName} · {item.objectName}</p>
          <label>SHA-256 of decrypted synthetic file<input value={digests[item.id] ?? ''}
            onChange={e => setDigests({ ...digests, [item.id]: e.target.value.trim() })} /></label>
          <button disabled={action.busy || !/^[a-f0-9]{64}$/i.test(digests[item.id] ?? '')}
            onClick={() => void action.run(() => api(`delivery/${item.id}/acknowledge`, { sha256: digests[item.id] }), 'Receipt acknowledged.')}>Acknowledge receipt</button>
        </article>)}
      </section>
    </>}
    <RunList test actionable={canReplay} refresh={refresh} />
  </>;
}

export function Notifications({ editable }: { editable: boolean }) {
  const notices = useCatalog<Notice[]>('notifications', true);
  const action = useAction(notices.reload);
  return <section><h2>Owner alerts</h2>
    <Feedback status={action.status} />
    <CatalogStatus error={notices.error} loading={!notices.data} empty={notices.data?.length === 0} />
    {notices.data?.map(item => <article className="registry-heading" key={item.id}>
      <div><p>{item.message}</p><small>{date(item.createdAt)}{item.readAt ? ' · Read' : ''}</small></div>
      {editable && !item.readAt && <button disabled={action.busy}
        onClick={() => void action.run(() => api(`notifications/${item.id}/read`, {}), 'Marked as read.')}>Mark as read</button>}
    </article>)}
  </section>;
}

export function Audit() {
  const audit = useCatalog<AuditRecord[]>('audit', true);
  return <section><h2>Audit events</h2>
    <CatalogStatus error={audit.error} loading={!audit.data} empty={audit.data?.length === 0} />
    {audit.data && audit.data.length > 0 && <div className="table-scroll"><table>
      <thead><tr><th>Time</th><th>Actor</th><th>Action</th><th>Detail</th></tr></thead>
      <tbody>{audit.data.map(item => <tr key={item.id}><td>{date(item.at)}</td><td>{item.actor}</td>
        <td>{label(item.action)}</td><td>{item.detail}<small className="object-name">{item.entity}</small></td></tr>)}</tbody>
    </table></div>}
  </section>;
}
