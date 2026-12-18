"""Bounded, opt-in HTTP comparison. Requires JDK21, Docker, Python3; use benchmark.ps1."""
import io
import shutil
import argparse, concurrent.futures, hashlib, hmac, json, os, pathlib, socket, statistics, subprocess, time, urllib.request, urllib.error, uuid
ROOT=pathlib.Path(__file__).resolve().parents[1]
OUT=ROOT/'build/benchmark-20261217'

def command(*args, **kwargs):
    kwargs.setdefault('timeout',30)
    return subprocess.check_output(list(args), text=True, **kwargs).strip()

def http(port, method, path, body=None, signed=False):
    data=json.dumps(body,separators=(',',':')).encode() if body is not None else None
    headers={'Content-Type':'application/json'}
    if signed: headers['X-Demo-Signature']=hmac.new(b'demo-signing-key',data,hashlib.sha256).hexdigest()
    request=urllib.request.Request(f'http://127.0.0.1:{port}{path}',data=data,headers=headers,method=method)
    start=time.perf_counter()
    try:
        with urllib.request.urlopen(request,timeout=20) as response:
            return response.status,json.load(response),(time.perf_counter()-start)*1000
    except urllib.error.HTTPError as error:
        return error.code,json.loads(error.read()),(time.perf_counter()-start)*1000

def free_port():
    with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]

def sql(container, statement):
    return command('docker','exec',container,'psql','-U','demo','-d','payments','-Atc',statement)

def percentile(samples, fraction):
    samples=sorted(samples);return samples[max(0,__import__('math').ceil(len(samples)*fraction)-1)]

class Stand:
    def __init__(self, name, source):
        self.name=name;self.source=source;self.containers=[];self.processes=[];self.logs=[]
        self.app=free_port();self.provider=free_port()
    def start(self):
        ports=[]
        for role in ['app','provider']:
            name=f'pay-bench-{self.name}-{role}-{uuid.uuid4().hex[:8]}'
            self.containers.append(name) # Track ownership before CLI can time out after creation.
            command('docker','run','-d','--name',name,'-p','127.0.0.1::5432','-e','POSTGRES_USER=demo','-e','POSTGRES_PASSWORD=demo','-e','POSTGRES_DB=payments','postgres:16.11-alpine','postgres','-c','log_error_verbosity=verbose',timeout=90)
            port=int(command('docker','port',name,'5432/tcp').rsplit(':',1)[1]);ports.append(port)
            deadline=time.monotonic()+45
            while True:
                result=subprocess.run(['docker','exec',name,'pg_isready','-U','demo','-d','payments'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=5)
                if result.returncode==0:break
                if time.monotonic()>deadline:raise TimeoutError('Database startup')
                time.sleep(.2)
        for i,role in enumerate(['app','provider']):
            env=os.environ.copy();env.update(DB_URL=f'jdbc:postgresql://127.0.0.1:{ports[i]}/payments',DB_USER='demo',DB_PASSWORD='demo',DEMO_SIGNING_KEY='demo-signing-key',PORT=str(self.app if role=='app' else self.provider),PROVIDER_URL=f'http://127.0.0.1:{self.provider}',DEMO_WEBHOOK_URL=f'http://127.0.0.1:{self.app}/webhooks/provider',RECONCILIATION_PAGE_SIZE='2',SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE='16')
            log=open(OUT/f'{self.name}-{role}.log','w',encoding='utf-8');self.logs.append(log)
            self.processes.append(subprocess.Popen(['java','-Xms96m','-Xmx192m','-jar',str(self.source/role/'build/libs'/f'{role}.jar')],env=env,stdout=log,stderr=subprocess.STDOUT))
        for port,path in [(self.app,'/exceptions'),(self.provider,'/provider/settlements')]:
            deadline=time.monotonic()+60
            while True:
                try:
                    if http(port,'GET',path)[0]==200:break
                except (OSError,ValueError):pass
                if any(p.poll() is not None for p in self.processes) or time.monotonic()>deadline:raise RuntimeError('Service startup; inspect benchmark logs')
                time.sleep(.2)
    def close(self):
        issues=[]
        for p in self.processes:
            try:
                if p.poll() is None:
                    p.terminate()
                    try:p.wait(timeout=10)
                    except subprocess.TimeoutExpired:p.kill();p.wait(timeout=5)
            except Exception as error:issues.append(str(error))
        for f in self.logs:
            try:f.close()
            except Exception as error:issues.append(str(error))
        for name in self.containers:
            try:
                exists=subprocess.run(['docker','inspect',name],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=10)
                if exists.returncode==1:continue
                exists.check_returncode()
                subprocess.run(['docker','rm','-f','-v',name],stdout=subprocess.DEVNULL,check=True,timeout=30)
            except Exception as error:issues.append(f'{name}: {error}')
        if issues:raise RuntimeError('Cleanup incomplete: '+'; '.join(issues))
    def batch(self, profile, clients, repeat):
        sql(self.containers[0],'TRUNCATE exceptions,webhook_receipts,credits,payments RESTART IDENTITY CASCADE')
        sql(self.containers[1],'TRUNCATE settlements RESTART IDENTITY')
        count=1 if profile=='single-hot' else (16 if profile=='duplicates' else (96 if profile=='mixed' else 64))
        for i in range(count):
            assert http(self.app,'PUT',f'/payments/p-{i}',{'amount_minor':1250,'currency':'EUR'})[0]==201
        if profile=='mixed':
            for i in range(32,96):
                assert http(self.provider,'PUT',f'/demo/settlements/r-{i}',{'payment_id':f'p-{i}','amount_minor':1250,'currency':'EUR'})[0]==201
        def deliver(i):
            payment=0 if profile=='single-hot' else (i//4 if profile=='duplicates' else i)
            event=i//2 if profile in ('duplicates','single-hot') else i
            body={'event_id':f'e-{event}','type':'payment.settled','provider_ref':f'r-{payment}','payment_id':f'p-{payment}','amount_minor':1250,'currency':'EUR'}
            try:
                status,response,elapsed=http(self.app,'POST','/webhooks/provider',body,True)
                return {'status':status,'result':response.get('result'),'ms':elapsed,'timeout':False}
            except Exception as e:return {'status':None,'error':type(e).__name__,'timeout':isinstance(e,TimeoutError) or isinstance(getattr(e,'reason',None),TimeoutError)}
        start=time.perf_counter()
        with concurrent.futures.ThreadPoolExecutor(max_workers=clients) as executor:
            import threading
            gate=threading.Event()
            stopped=threading.Event()
            deadline=time.monotonic()+60
            def worker(i):
                gate.wait(timeout=10)
                if stopped.is_set():raise concurrent.futures.CancelledError()
                return deliver(i)
            def collect(futures):
                try:
                    results=[]
                    for future in futures:
                        remaining=deadline-time.monotonic()
                        if remaining<=0:raise TimeoutError('Batch deadline exceeded')
                        row=future.result(timeout=remaining)
                        if row['status']!=200:raise RuntimeError(f'HTTP failure; batch stopped: {row}')
                        results.append(row)
                    return results
                except BaseException:
                    stopped.set()
                    for future in futures:future.cancel()
                    raise
            futures=[executor.submit(worker,i) for i in range(64)]
            # A separate worker starts reconciliation concurrently, even at one webhook client.
            # Webhook executor has exactly `clients` workers; reconciliation gets its own thread.
            gate.set()
            reconciliation=None
            if profile=='mixed':
                with concurrent.futures.ThreadPoolExecutor(max_workers=1) as rec:
                    reconciliation=rec.submit(http,self.app,'POST','/reconciliation-runs')
                    results=collect(futures)
                    webhook_elapsed=time.perf_counter()-start
                    reconciliation=reconciliation.result(timeout=max(.001,deadline-time.monotonic()))
            else:
                results=collect(futures)
                webhook_elapsed=time.perf_counter()-start
        elapsed=time.perf_counter()-start
        expected_receipts=32 if profile in ('duplicates','single-hot') else 64
        actual=sql(self.containers[0],"SELECT (SELECT count(*) FROM credits)||','||(SELECT COALESCE(sum(amount_minor),0) FROM credits)||','||(SELECT count(*) FROM webhook_receipts)||','||(SELECT count(*) FROM payments WHERE state='settled')||','||(SELECT count(*) FROM exceptions)")
        expected=f'{count},{count*1250},{expected_receipts},{count},0'
        assert actual==expected,(self.name,profile,actual,expected)
        assert all(r['status']==200 for r in results),results
        if reconciliation:assert reconciliation[0]==200,reconciliation
        timings=[r['ms'] for r in results if r['status']==200]
        logs=''.join(command('docker','logs',name,stderr=subprocess.STDOUT) for name in self.containers)
        return {'variant':self.name,'profile':profile,'clients':clients,'repeat':repeat,'attempts':64,'successful':len(timings),'unique_credits':count,'sql':actual,'requests_per_second':64/webhook_elapsed,'p50_ms':percentile(timings,.5),'p95_ms':percentile(timings,.95),'errors':sum(r['status']!=200 for r in results),'timeouts':sum(r['timeout'] for r in results),'deadlocks_40P01':logs.count('40P01'),'automatic_retries':0,'reconciliation_ms':reconciliation[2] if reconciliation else None,'reconciliation_summary':reconciliation[1] if reconciliation else None}

def global_wait_probe(stand):
    assert http(stand.app,'PUT','/payments/probe',{'amount_minor':1250,'currency':'EUR'})[0]==201
    holder=subprocess.Popen(['docker','exec','-i',stand.containers[0],'psql','-U','demo','-d','payments','-At'],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True)
    executor=concurrent.futures.ThreadPoolExecutor(max_workers=2)
    try:
        holder.stdin.write("BEGIN; SELECT pg_advisory_xact_lock(5631001); SELECT 'HELD';\n");holder.stdin.flush()
        def ready():
            while True:
                line=holder.stdout.readline()
                if not line:raise RuntimeError('Holder exited')
                if line.strip()=='HELD':return
        executor.submit(ready).result(timeout=10)
        payload={'event_id':'probe-event','type':'payment.settled','provider_ref':'probe-ref','payment_id':'probe','amount_minor':1250,'currency':'EUR'}
        delivery=executor.submit(http,stand.app,'POST','/webhooks/provider',payload,True)
        deadline=time.monotonic()+10
        waiting=0
        while time.monotonic()<deadline:
            waiting=int(sql(stand.containers[0],"SELECT count(*) FROM pg_locks WHERE locktype='advisory' AND NOT granted"))
            if waiting:break
            if delivery.done():raise AssertionError('Global request unexpectedly completed')
            time.sleep(.05)
        assert waiting>0
        assert not delivery.done()
        holder.stdin.write('COMMIT;\n');holder.stdin.flush()
        status,body,_=delivery.result(timeout=20)
        assert status==200 and body['result']=='credited'
        return {'blocked_advisory_requests_before_release':waiting,'after_release':body}
    finally:
        holder.stdin.close()
        try:holder.wait(timeout=5)
        except subprocess.TimeoutExpired:holder.kill();holder.wait(timeout=5)
        holder.stdout.close();holder.stderr.close();executor.shutdown(wait=True,cancel_futures=True)

def main():
    global OUT
    parser=argparse.ArgumentParser()
    parser.add_argument('--baseline-ref',default='6549e911f9c4a8d44bf22b330aeea0831f3b01d2')
    parser.add_argument('--output',default='build/benchmark-20261217')
    args=parser.parse_args()
    OUT=(ROOT/args.output).resolve()
    if not OUT.is_relative_to(ROOT/'build'):raise ValueError('Output must be inside ignored build directory')
    OUT.mkdir(parents=True,exist_ok=False) # Never append or overwrite a prior run.
    profiles=['independent','duplicates','mixed','single-hot']
    run_id=uuid.uuid4().hex
    baseline=OUT/'baseline';baseline.mkdir(exist_ok=True)
    import tarfile
    archive=subprocess.check_output(['git','archive',args.baseline_ref],cwd=ROOT)
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:tar.extractall(baseline,filter='data')
    subprocess.run(['cmd','/c','gradlew.bat',':app:bootJar',':provider:bootJar','--console=plain'],cwd=baseline,check=True,timeout=240)
    metadata={'baseline_ref':args.baseline_ref,'candidate_head':command('git','rev-parse','HEAD',cwd=ROOT),'candidate_dirty':bool(command('git','status','--porcelain',cwd=ROOT)),'python':__import__('sys').version,'platform':__import__('platform').platform(),'cpu_count':os.cpu_count(),'docker':command('docker','version','--format','{{.Server.Version}}'),'pool':16,'page_size':2,'attempts':64,'warmup_batches':1,'repeats':3,'concurrency':[1,4,16]}
    metadata['java']=subprocess.run(['java','-version'],capture_output=True,text=True,check=True).stderr.strip()
    metadata['docker_resources']=command('docker','info','--format','CPU={{.NCPU}} Memory={{.MemTotal}}')
    frozen={}
    for variant,source in [('global',baseline),('granular',ROOT)]:
        dest=OUT/'frozen'/variant
        for role in ['app','provider']:
            target=dest/role/'build/libs'/f'{role}.jar'
            target.parent.mkdir(parents=True,exist_ok=True)
            shutil.copy2(source/role/'build/libs'/f'{role}.jar',target)
            target.chmod(0o444) # Frozen copy; never rebuilt or overwritten by this run.
        frozen[variant]=dest
    def artifact_hashes():
        return {f'{variant}-{role}':hashlib.sha256((source/role/'build/libs'/f'{role}.jar').read_bytes()).hexdigest()
                for variant,source in frozen.items() for role in ['app','provider']}
    before=artifact_hashes()
    metadata.update(run_id=run_id,profiles=profiles,jar_sha256_before=before)
    (OUT/'environment.json').write_text(json.dumps(metadata,indent=2),encoding='utf-8')
    stands=[Stand(variant,source) for variant,source in frozen.items()];rows=[]
    try:
        for s in stands:s.start()
        (OUT/'global-lock-probe.json').write_text(json.dumps(global_wait_probe(stands[0]),indent=2))
        # One identical unmeasured warmup per profile/level/variant.
        for profile in profiles:
            for clients in [1,4,16]:
                for s in stands:s.batch(profile,clients,0)
                for repeat in [1,2,3]:
                    for s in stands if repeat%2 else list(reversed(stands)):
                        row=s.batch(profile,clients,repeat);row['run_id']=run_id;rows.append(row)
                        (OUT/'results.json').write_text(json.dumps(rows,indent=2))
                        print(s.name,profile,clients,repeat,round(row['requests_per_second'],1),flush=True)
    finally:
        issues=[]
        for s in reversed(stands):
            try:s.close()
            except Exception as error:issues.append(str(error))
        after=artifact_hashes()
        (OUT/'artifact-integrity.json').write_text(json.dumps({'run_id':run_id,'before':before,'after':after,'unchanged':before==after,'cleanup_errors':issues},indent=2),encoding='utf-8')
        if before!=after:raise AssertionError('Frozen benchmark JAR changed during run')
        if issues:raise RuntimeError('Stand cleanup incomplete: '+'; '.join(issues))
    keys={(r['variant'],r['profile'],r['clients'],r['repeat']) for r in rows}
    assert len(rows)==len(keys)==72 and sum(r['attempts'] for r in rows)==4608
    assert all(r['run_id']==run_id for r in rows)
    (OUT/'completion.json').write_text(json.dumps({'run_id':run_id,'completed':True,'unique_series':72,'webhook_attempts':4608,'frozen_jars_unchanged':True},indent=2),encoding='utf-8')

if __name__=='__main__':main()
