import { useEffect, useRef, useState } from 'react';
import type { FormEvent, SyntheticEvent } from 'react';
import { createRoot } from 'react-dom/client';
import { api, errorMessage, session, signOut } from './api';
import type { Session } from './api';
import type { Draft, Participant, Endpoint, TransferDirection } from './models';
import { routeDirection, transferDirections } from './models';
import { SchemaSample } from './schema';
import { SchemaStudio } from './schema-studio';
import { SenderInstructions } from './sender-guide';
import type { Schema } from './schema';
import { ActiveRouting, ContractPanel, Endpoints, KeyManagement, useCatalog } from './control';
import type { Settings } from './control';
import { Audit, Notifications, TestCenter, TransferScreen } from './operations';
import type { Run } from './operations';
import './style.css';

type DraftInput = Pick<Draft, 'name' | 'participantId' | 'destinationEndpointIds' | 'fields' | 'candidateSchema' | 'direction'>;
type DestinationChoice = { participantId: string; endpointId: string };

const pages = [
  'Overview', 'Participants', 'Schema Studio', 'AI Studio', 'File Registry', 'Endpoints', 'Transfers',
  'Key Management', 'Test Center', 'Settings',
] as const;

type Page = typeof pages[number];
type NavigationSection = { label: string; pages: readonly Page[] };

const workspaceSections: NavigationSection[] = [
  { label: 'Overview', pages: ['Overview'] },
  { label: 'Schemas', pages: ['Schema Studio'] },
  { label: 'File setup', pages: ['File Registry', 'Endpoints'] },
  { label: 'Operations', pages: ['Transfers', 'Test Center'] },
  { label: 'Settings', pages: ['Settings'] },
];

const pageLabels: Partial<Record<Page, string>> = {
  'File Registry': 'Files',
  Endpoints: 'Connections',
  'Test Center': 'Tests & approvals',
};

function ParticipantForm({ onSaved, admin }: { onSaved: (participant: Participant) => void; admin: boolean }) {
  const [ownerSubject, setOwnerSubject] = useState('');
  const [intakeSubject, setIntakeSubject] = useState('');
  const [contactEmail, setContactEmail] = useState('');
  const [name, setName] = useState('');
  const [owner, setOwner] = useState('');
  const [type, setType] = useState<Participant['type']>('External');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (saving) return;
    setSaving(true);
    setError('');
    try {
      const participant = await api<Participant>('participants', {
        name: name.trim(), owner: owner.trim(), type,
        ownerSubject: ownerSubject.trim() || null, intakeSubject: intakeSubject.trim() || null, contactEmail: contactEmail.trim() || null,
      });
      onSaved(participant);
      setName('');
      setOwner('');
      setOwnerSubject('');
      setIntakeSubject('');
      setContactEmail('');
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setSaving(false);
    }
  }

  return (
    <section>
      <h2>Register participant</h2>
      <form onSubmit={submit}>
        <fieldset disabled={saving}>
          <label>Name<input required value={name} onChange={event => setName(event.target.value)} /></label>
          <label>File owner / contact<input required value={owner} onChange={event => setOwner(event.target.value)} /></label>
          <label>
            Type
            <select value={type} onChange={event => setType(event.target.value as Participant['type'])}>
              <option>External</option>
              <option>Internal</option>
            </select>
          </label>
          <label>Contact email<input type="email" value={contactEmail} onChange={event => setContactEmail(event.target.value)} /></label>
          {admin && <>
            <label>Owner identity (OIDC subject)<input value={ownerSubject} onChange={event => setOwnerSubject(event.target.value)} /></label>
            <label>Intake identity (OIDC subject)<input value={intakeSubject} onChange={event => setIntakeSubject(event.target.value)} /></label>
          </>}
          {error && <p className="alert" role="alert">{error}</p>}
          <button className="primary" disabled={!name.trim() || !owner.trim()}>Register</button>
        </fieldset>
      </form>
    </section>
  );
}

function DraftEditor({ initialDraft, sources, participants, endpoints, endpointError, onConnections, onSaved, onCancel }: {
  initialDraft?: Draft;
  sources: Participant[];
  participants: Participant[];
  endpoints: Endpoint[] | null;
  endpointError: string;
  onConnections: (section: 'Endpoints' | 'Participants') => void;
  onSaved: (draft: Draft) => void;
  onCancel: () => void;
}) {
  const [name, setName] = useState(initialDraft?.name ?? '');
  const [direction, setDirection] = useState<TransferDirection | ''>(initialDraft?.direction ?? '');
  const [source, setSource] = useState(initialDraft?.participantId ?? '');
  const [proposal, setProposal] = useState<Schema | null>(initialDraft?.candidateSchema ?? null);
  const fields = proposal?.fields.map(field => field.name) ?? initialDraft?.fields ?? [];
  const savedEndpointIds = initialDraft?.destinationEndpointIds;
  const [destinations, setDestinations] = useState<DestinationChoice[]>(() =>
    (savedEndpointIds?.length ? savedEndpointIds : ['']).map(endpointId => ({ participantId: '', endpointId })));
  const [saveError, setSaveError] = useState('');
  const [reading, setReading] = useState(false);
  const [saving, setSaving] = useState(false);
  const route = direction ? transferDirections[direction] : undefined;
  const directionChosen = Boolean(route || initialDraft);
  const fromPartners = sources.filter(participant => !route || participant.type === route.from);
  const sourceType = sources.find(participant => participant.id === source)?.type;
  const destinationEndpoints = (endpoints ?? []).filter(endpoint => !route || endpoint.type === route.to);
  const toPartners = new Map<string, string>();
  for (const participant of participants) {
    if (!route || participant.type === route.to) toPartners.set(participant.id, participant.name);
  }
  for (const endpoint of destinationEndpoints) {
    if (!toPartners.has(endpoint.participantId)) toPartners.set(endpoint.participantId, endpoint.participantName ?? endpoint.name);
  }
  const formComplete = directionChosen && Boolean(name.trim()) && fromPartners.some(partner => partner.id === source)
    && fields.length > 0 && destinations.every(choice => destinationEndpoints.some(endpoint => endpoint.id === choice.endpointId));

  function changeDirection(next: TransferDirection | '') {
    setDirection(next);
    setSource('');
    setDestinations([{ participantId: '', endpointId: '' }]);
    setSaveError('');
  }

  function changeDestination(index: number, choice: DestinationChoice) {
    setDestinations(previous => previous.map((item, position) => position === index ? choice : item));
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!formComplete || reading || saving) return;
    setSaving(true);
    setSaveError('');
    const input: DraftInput = {
      name: name.trim(),
      participantId: source,
      destinationEndpointIds: destinations.map(choice => choice.endpointId),
      fields,
      candidateSchema: proposal ?? undefined,
      direction: direction || undefined,
    };
    try {
      const saved = initialDraft
        ? await api<Draft>(`drafts/${initialDraft.id}/versions`, {
          baseVersion: initialDraft.version,
          name: input.name,
          destinationEndpointIds: input.destinationEndpointIds,
          fields: input.fields,
          candidateSchema: input.candidateSchema,
        })
        : await api<Draft>('drafts', input);
      onSaved(saved);
    } catch (failure) {
      setSaveError(errorMessage(failure));
    } finally {
      setSaving(false);
    }
  }

  return (
    <section>
      {initialDraft && <h2>{initialDraft.name}</h2>}
      <p className="muted">
        {initialDraft
          ? `Editing from version ${initialDraft.version}. Choose a new sample to update the fields.`
          : 'Use a sanitized sample to discover the file format and field types.'}
      </p>
      <form onSubmit={submit}>
        <fieldset disabled={saving}>
          <div className="form-grid">
            <label>Direction
              <select required={!initialDraft} disabled={Boolean(initialDraft)} value={direction}
                onChange={event => changeDirection(event.target.value as TransferDirection | '')}>
                <option value="">{initialDraft ? 'Existing route' : 'Choose direction'}</option>
                {Object.entries(transferDirections).map(([value, item]) => (
                  <option key={value} value={value}>{item.label} · {item.from} → {item.to}</option>
                ))}
              </select>
            </label>
            <label>From partner
              <select required disabled={Boolean(initialDraft) || !directionChosen} value={source} onChange={event => setSource(event.target.value)}>
                <option value="">Choose {route ? route.from.toLowerCase() + ' ' : ''}partner</option>
                {fromPartners.map(partner => <option key={partner.id} value={partner.id}>{partner.name} · {partner.type}</option>)}
              </select>
            </label>
          </div>
          {route && !fromPartners.length && <div className="actions">
            <p className="muted">Add an eligible {route.from.toLowerCase()} source in Connections.</p>
            <button type="button" onClick={() => onConnections('Participants')}>Open participants</button>
          </div>}
          <fieldset className="destinations" disabled={!directionChosen}>
            <legend>Destinations</legend>
            {directionChosen && endpointError && <p role="alert" className="alert">{endpointError}</p>}
            {directionChosen && !endpoints && !endpointError && <p role="status">Loading connections…</p>}
            {directionChosen && endpoints && !toPartners.size && <div className="actions">
              <p className="muted">Add a {route?.to.toLowerCase() ?? 'destination'} partner in Connections.</p>
              <button type="button" onClick={() => onConnections('Participants')}>Open participants</button>
            </div>}
            {initialDraft && !savedEndpointIds?.length && Boolean(destinationEndpoints.length) &&
              <p className="muted">Choose endpoints for the saved destination labels: {initialDraft.destinations.join(', ')}.</p>}
            {destinations.map((choice, index) => {
              const target = destinationEndpoints.find(item => item.id === choice.endpointId);
              const participantId = choice.participantId || target?.participantId || '';
              const partnerEndpoints = destinationEndpoints.filter(item => item.participantId === participantId);
              const options = partnerEndpoints.filter(item =>
                !destinations.some((other, position) => position !== index && other.endpointId === item.id));
              return <div className="route-row" key={index}>
                <label>To partner{index > 0 ? ` ${index + 1}` : ''}
                  <select required value={participantId} onChange={event => {
                    changeDestination(index, { participantId: event.target.value, endpointId: '' });
                  }}>
                    <option value="">Choose {route ? route.to.toLowerCase() + ' ' : ''}partner</option>
                    {[...toPartners].map(([id, name]) => <option key={id} value={id}>{name}</option>)}
                  </select>
                </label>
                <label>Destination endpoint{index > 0 ? ` ${index + 1}` : ''}
                  <select required disabled={!participantId} value={choice.endpointId}
                    onChange={event => changeDestination(index, { participantId, endpointId: event.target.value })}>
                    <option value="">Choose endpoint</option>
                    {choice.endpointId && !target && <option value={choice.endpointId} disabled>Endpoint unavailable</option>}
                    {options.map(option => <option key={option.id} value={option.id}>{option.name} · {option.protocol}</option>)}
                  </select>
                </label>
                {destinations.length > 1 && (
                  <button type="button" aria-label={`Remove destination ${index + 1}`} onClick={() => {
                    setDestinations(previous => previous.filter((_, position) => position !== index));
                  }}>Remove</button>
                )}
                {participantId && endpoints && !partnerEndpoints.length && <div className="actions route-note">
                  <small>Register an endpoint for {toPartners.get(participantId)}.</small>
                  <button type="button" onClick={() => onConnections('Endpoints')}>Open endpoints</button>
                </div>}
                {target && <small className="route-note">{routeDirection(sourceType, target.type)} · <code>{target.address}</code></small>}
              </div>;
            })}
            {destinationEndpoints.length > destinations.length && <button type="button"
              disabled={destinations.length >= 32 || destinations.some(choice => !choice.endpointId)}
              onClick={() => setDestinations(previous => [...previous, { participantId: '', endpointId: '' }])}>Add destination</button>}
          </fieldset>
          <label>File name<input required value={name} onChange={event => setName(event.target.value)} /></label>
          <SchemaSample value={proposal} onChange={setProposal} onReading={setReading} />
          {!proposal && fields.length > 0 && <p className="muted">Saved fields: {fields.join(', ')}</p>}
          {saveError && <p className="alert" role="alert">{saveError}</p>}
          <div className="actions">
            <button className="primary" disabled={!formComplete || reading || saving}>
              {initialDraft ? 'Save new version' : 'Save draft'}
            </button>
            <button type="button" onClick={onCancel}>Back to files</button>
          </div>
        </fieldset>
      </form>
    </section>
  );
}

function DraftSummary({ draft, source }: { draft: Draft; source?: string }) {
  return (
    <>
      <div className="flow">
        <span>{source ?? 'Source participant'}</span>
        <i aria-hidden="true">→</i>
        <span>Validate</span>
        <i aria-hidden="true">→</i>
        <div>{draft.destinations.map((destination, index) => <span key={index}>{destination}</span>)}</div>
      </div>
      <p>{draft.fields.join(' · ')}</p>
    </>
  );
}

function RegistryCard({ draft, source, onRevise, participants, editable, onChange, onTests, initiallyOpen }: {
  draft: Draft; source?: string; onRevise: () => void; participants: Participant[]; editable: boolean; onChange: () => void;
  onTests: () => void; initiallyOpen: boolean;
}) {
  const [showContract, setShowContract] = useState(initiallyOpen);
  const [showActive, setShowActive] = useState(false);
  const [showSenderInstructions, setShowSenderInstructions] = useState(false);
  const [versions, setVersions] = useState<Draft[] | null>(null);
  const [historyError, setHistoryError] = useState('');

  async function loadHistory(event: SyntheticEvent<HTMLDetailsElement>) {
    if (!event.currentTarget.open) return;
    setHistoryError('');
    setVersions(null);
    try {
      setVersions(await api<Draft[]>(`drafts/${draft.id}/versions`));
    } catch (failure) {
      setHistoryError(errorMessage(failure));
    }
  }

  return (
    <section>
      <div className="registry-heading">
        <div><small>{draft.status} · Version {draft.version}{draft.direction && ` · ${transferDirections[draft.direction].label}`}</small><h2>{draft.name}</h2></div>
        {editable && <button onClick={onRevise}>Revise draft</button>}
      </div>
      {draft.activeVersion != null && draft.activeVersion !== draft.version && <details
        onToggle={event => setShowActive(event.currentTarget.open)}>
        <summary>Live routing · Version {draft.activeVersion}</summary>
        {showActive && <ActiveRouting draft={draft} source={participants.find(item => item.id === draft.participantId)} />}
      </details>}
      <details open={showContract} onToggle={event => setShowContract(event.currentTarget.open)}><summary>Transfer setup</summary>
        {showContract && <ContractPanel draft={draft} participants={participants} editable={editable} onChange={onChange} onTests={onTests} />}
      </details>
      {editable && draft.activeVersion != null && <details onToggle={event => setShowSenderInstructions(event.currentTarget.open)}>
        <summary>Sender instructions</summary>
        {showSenderInstructions && <SenderInstructions draft={draft} />}
      </details>}
      <details onToggle={loadHistory}>
        <summary>Version history</summary>
        {historyError && <p role="alert">{historyError}</p>}
        {!historyError && !versions && <p role="status">Loading versions…</p>}
        {versions?.map(version => (
          <article key={version.version}>
            <h3>Version {version.version} · {version.name}</h3>
            <DraftSummary draft={version} source={source} />
          </article>
        ))}
      </details>
    </section>
  );
}

function Workspace({ identity }: { identity: Session }) {
  const admin = identity.roles.includes('ROLE_ADMIN');
  const editable = admin || identity.roles.includes('ROLE_OWNER');
  const operator = identity.roles.includes('ROLE_OPERATOR');
  const settings = useCatalog<Settings>('settings');
  const live = useCatalog<Run[]>('transfers', true);

  const [page, setPage] = useState<Page>('File Registry');
  const endpoints = useCatalog<Endpoint[]>('endpoints', false, page === 'AI Studio');
  const [participants, setParticipants] = useState<Participant[]>([]);
  const [drafts, setDrafts] = useState<Draft[]>([]);
  const [editor, setEditor] = useState<{ key: number; draft?: Draft }>({ key: 0 });
  const [returnToFile, setReturnToFile] = useState(false);
  const [openFileId, setOpenFileId] = useState<string>();
  const [light, setLight] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const currentLoad = useRef(0);

  async function loadWorkspace() {
    const load = ++currentLoad.current;
    setLoading(true);
    setError('');
    try {
      const [people, registrations] = await Promise.all([
        api<Participant[]>('participants'),
        api<Draft[]>('drafts'),
      ]);
      if (load === currentLoad.current) {
        setParticipants(people);
        setDrafts(registrations);
      }
    } catch (failure) {
      if (load === currentLoad.current) setError(errorMessage(failure));
    } finally {
      if (load === currentLoad.current) setLoading(false);
    }
  }

  useEffect(() => { void loadWorkspace(); }, []);

  function openEditor(draft?: Draft) {
    setEditor(previous => ({ key: previous.key + 1, draft }));
    setReturnToFile(false);
    setPage('AI Studio');
  }

  function draftSaved(draft: Draft) {
    setDrafts(previous => [draft, ...previous.filter(item => item.id !== draft.id)]);
    setOpenFileId(draft.id);
    setEditor(previous => ({ key: previous.key + 1 }));
    setReturnToFile(false);
    setPage('File Registry');
    void loadWorkspace();
  }

  function participantSaved(participant: Participant) {
    setParticipants(previous => [...previous, participant]);
    void loadWorkspace();
  }

  function sourceName(draft: Draft) {
    return participants.find(participant => participant.id === draft.participantId)?.name;
  }

  const owned = participants.filter(participant => admin || (editable && participant.ownerSubject === identity.subject));
  const navigation = workspaceSections;
  const connections = page === 'Endpoints' || page === 'Participants' || page === 'Key Management';
  const navigationPage = page === 'AI Studio' ? 'File Registry' : connections ? 'Endpoints' : page;
  const currentSection = navigation.find(section => section.pages.includes(navigationPage));
  const pageTitle = page === 'AI Studio' ? (editor.draft ? 'Revise file' : 'New file') : pageLabels[navigationPage] ?? page;
  const activeCount = drafts.filter(item => item.activeVersion != null).length;
  const pending = live.data?.reduce((sum, run) => sum + run.deliveries.filter(delivery =>
    ['QUEUED', 'SENDING', 'RETRY'].includes(delivery.state)).length, 0) ?? 0;

  return (
    <div className={light ? 'app light' : 'app'}>
      <aside>
        <h2>⇄ IntelliTransfer <em>AI</em></h2>
        <nav aria-label="Workspace sections" className="workspace-navigation">
          {navigation.map(section => (
            <button key={section.label} className={section === currentSection ? 'selected' : ''}
              aria-current={section === currentSection ? 'location' : undefined}
              onClick={() => { if (section !== currentSection) setPage(section.pages[0]); }}>{section.label}</button>
          ))}
        </nav>
        <small>{settings.data?.local ? 'LOCAL WORKSPACE' : 'SECURE TRANSFER'}</small>
      </aside>
      <main>
        <header className="workspace-header"><div className="actions">
          <button onClick={() => setLight(!light)}>◐ Theme</button><button onClick={() => void signOut()}>Sign out</button>
        </div></header>
        {currentSection && currentSection.pages.length > 1 && <nav className="section-navigation" aria-label={`${currentSection.label} screens`}>
          {currentSection.pages.map(item => (
            <button key={item} aria-current={item === navigationPage ? (item === page ? 'page' : 'location') : undefined}
              onClick={() => setPage(item)}>{pageLabels[item] ?? item}</button>
          ))}
        </nav>}
        <h1>{pageTitle}</h1>
        {error && <p role="alert" className="alert">{error} <button onClick={loadWorkspace}>Reconnect</button></p>}
        {page === 'Overview' && (
          <>
            <div className="metrics">
              <section><small>Participants</small><h2>{participants.length}</h2></section>
              <section><small>Active registrations</small><h2>{activeCount}</h2></section>
              <section><small>Pending deliveries</small><h2>{pending}</h2></section>
            </div>
            <section>
              <h2>Start your first integration</h2>
              <p>Register a participant, inspect a sample and configure multiple destinations.</p>
              {editable && <button className="primary" onClick={() => setPage('Participants')}>Register participant →</button>}
            </section>
          </>
        )}
        {connections && (
          <>
            {returnToFile && <button onClick={() => { setReturnToFile(false); setPage('AI Studio'); }}>Back to file setup</button>}
            <details className="workspace-disclosure" open={page === 'Endpoints'}>
              <summary>Endpoints</summary>
              <Endpoints ownerList={participants} admin={admin} local={Boolean(settings.data?.local)} />
            </details>
            <details className="workspace-disclosure" open={page === 'Participants'}>
              <summary>Participants</summary>
              {editable && <ParticipantForm onSaved={participantSaved} admin={admin} />}
              <section>
                <h2>Registered participants</h2>
                {loading && <p role="status">Loading participants…</p>}
                {!loading && participants.length === 0 && <p>No participants registered.</p>}
                {participants.map(participant => (
                  <article key={participant.id}>{participant.name} · {participant.type} · {participant.owner}
                    {participant.contactEmail && <p className="muted">{participant.contactEmail}</p>}
                  </article>
                ))}
              </section>
            </details>
            <details className="workspace-disclosure" open={page === 'Key Management'}>
              <summary>PGP keys</summary>
              <KeyManagement participants={owned} admin={admin} editable={editable} />
            </details>
          </>
        )}
        {editable && <div hidden={page !== 'AI Studio'}>
          {owned.length === 0 ? (
            <section>
              {loading ? <p role="status">Loading participants…</p> : (
                <button className="primary" onClick={() => setPage('Participants')}>Register a participant first</button>
              )}
            </section>
          ) : (
            <DraftEditor key={editor.key} initialDraft={editor.draft} sources={owned} participants={participants}
              endpoints={endpoints.data} endpointError={endpoints.error}
              onConnections={section => { setReturnToFile(true); setPage(section); }}
              onSaved={draftSaved} onCancel={() => setPage('File Registry')} />
          )}
        </div>}
        {page === 'File Registry' && (
          <>
            <div className="actions">
              {editable && <button className="primary" onClick={() => openEditor()}>New file</button>}
              <button disabled={loading} onClick={loadWorkspace}>Refresh registry</button>
            </div>
            {loading && <p role="status">Loading drafts…</p>}
            {!loading && drafts.length === 0 && <p>No file drafts yet.</p>}
            {drafts.map((draft, index) => (
              <RegistryCard key={`${draft.id}/${draft.version}`} draft={draft} source={sourceName(draft)}
                onRevise={() => openEditor(draft)} participants={participants}
                initiallyOpen={openFileId ? openFileId === draft.id : index === 0} onTests={() => setPage('Test Center')}
                editable={owned.some(participant => participant.id === draft.participantId)} onChange={loadWorkspace} />
            ))}
          </>
        )}
        {page === 'Schema Studio' && <SchemaStudio identity={identity} aiAvailable={Boolean(settings.data?.ai)} />}
        {page === 'Transfers' && <TransferScreen drafts={drafts.filter(draft =>
          !editable || owned.some(participant => participant.id === draft.participantId))} canSubmit={editable} canReplay={editable || operator} />}
        {page === 'Test Center' && <TestCenter editable={editable} canReplay={editable || operator} />}
        {page === 'Transfers' && <>
          <details className="workspace-disclosure"><summary>Notifications</summary><Notifications editable={editable} /></details>
          <details className="workspace-disclosure"><summary>Audit log</summary><Audit /></details>
        </>}
        {page === 'Settings' && <><section><h2>Access and data protection</h2>
          <p>{settings.data?.local ? 'Local account' : 'Enterprise single sign-on'} · {identity.roles.map(role => role.replace('ROLE_', '')).join(', ')}</p>
          <p>Malware scanning {settings.data?.malwareScanning ? 'enabled' : 'disabled'}</p>
          <p>{settings.data?.local ? 'Local file storage' : 'KMS-encrypted S3 storage'} · SHA-256 integrity tracking</p>
          <button onClick={() => setPage('Key Management')}>Open PGP keys</button>
        </section><section><h2>Workspace configuration</h2>
          <p>Signed in as <code>{identity.subject}</code></p>
          {!settings.data && <p role="status">{settings.error || 'Loading configuration…'}</p>}
          {settings.data && <dl><dt>Upload limit</dt><dd>{Math.round(settings.data.maxBytes / 1048576)} MiB</dd>
            <dt>Schema classification</dt><dd>{settings.data.ai ? 'AI and deterministic parser' : 'Deterministic parser'}</dd>
            <dt>Storage</dt><dd>{settings.data.local ? 'Local workspace' : 'Encrypted S3'}</dd></dl>}
        </section></>}
      </main>
    </div>
  );
}

function App() {
  const [identity, setIdentity] = useState<Session | null>(null);
  const [failure, setFailure] = useState('');
  useEffect(() => { void session().then(setIdentity).catch(error => setFailure(errorMessage(error))); }, []);
  if (identity?.subject && identity.roles.some(role => ['ROLE_ADMIN', 'ROLE_OWNER', 'ROLE_OPERATOR', 'ROLE_VIEWER'].includes(role))) {
    return <Workspace identity={identity} />;
  }
  return <div className="app login-shell"><main><section>
    <h1>IntelliTransfer AI</h1>
    <p>Secure file exchange</p>
    {failure && <p role="alert" className="alert">{failure}</p>}
    {!failure && !identity && <p role="status">Loading workspace…</p>}
    {identity && !identity.subject && <a className="primary button-link" href={identity.loginUrl}>Sign in</a>}
    {identity?.subject && <><p>{identity.roles.includes('ROLE_PARTNER')
      ? 'Partner service accounts submit files through the transfer API. Ask the file owner for sender instructions.'
      : 'Your account needs an IntelliTransfer staff role.'}</p><button onClick={() => void signOut()}>Sign out</button></>}
  </section></main></div>;
}

createRoot(document.getElementById('root')!).render(<App />);
