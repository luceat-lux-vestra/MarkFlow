#!/usr/bin/env node
// Staged independent metadata authority. No write token, polling, or status publication.
// Pending product observation is NOT product success; native AND enforcement is a later acceptance obligation.
'use strict';
const fs = require('node:fs');
const {execFileSync} = require('node:child_process');
const sha = s=>typeof s==="string"&&/^[0-9a-f]{40}$/.test(s);
function assert(ok,message){if(!ok)throw Error(message)}

function identity(pr){return {number:pr?.number,head:pr?.head?.sha,base:pr?.base?.sha,headRepo:pr?.head?.repo?.id,baseRepo:pr?.base?.repo?.id,baseRef:pr?.base?.ref,draft:pr?.draft,title:pr?.title}}

function validIdentity(p){return Number.isSafeInteger(p.number)&&p.number>0&&sha(p.head)&&sha(p.base)&&Number.isSafeInteger(p.headRepo)&&p.headRepo>0&&Number.isSafeInteger(p.baseRepo)&&p.baseRepo>0&&typeof p.baseRef==="string"&&p.baseRef.length>0&&typeof p.draft==="boolean"&&typeof p.title==="string"}

function context(event,live,merge,commit,repo){
 const p=identity(event.pull_request),q=identity(live);
 assert(validIdentity(p)&&validIdentity(q)&&p.baseRepo===repo,"invalid event identity");
 assert(JSON.stringify(p)===JSON.stringify(q)&&live.state==="open","stale or changed PR identity");
 assert(sha(merge)&&live.merge_commit_sha===merge&&commit.sha===merge&&Array.isArray(commit.parents)&&commit.parents.length===2&&commit.parents[0]?.sha===p.base&&commit.parents[1]?.sha===p.head,"unverified current composition");
 assert(["opened","synchronize","reopened","edited","ready_for_review"].includes(event.action),"unknown event");
 return p;
}

function marker(p,merge,action,attempt){return `Product identity PR-${p.number} BR-${p.baseRef} BASE-${p.base} HEAD-${p.head} MERGE-${merge} REPOS-${p.baseRepo}-${p.headRepo} DRAFT-${p.draft} ACTION-${action} ATTEMPT-${attempt}`}

function complete(payload,key){assert(Array.isArray(payload?.[key])&&Number.isSafeInteger(payload.total_count)&&payload.total_count===payload[key].length,"incomplete API collection");return payload[key]}

const gateLimits={pageSize:100,maxPages:5,maxCompetitors:20};
function readGateChecks(api,ref){
 const {pageSize,maxPages}=gateLimits;
 assert(typeof ref==="string"&&/^[0-9a-f]{40}$/.test(ref),"invalid check reference");
 // The ref endpoint only exposes the newest 1000 check suites.
 const suites=api("commits/"+ref+"/check-suites?per_page=1");
 assert(Number.isSafeInteger(suites?.total_count)&&suites.total_count>=0&&suites.total_count<=1000&&Array.isArray(suites.check_suites)&&suites.check_suites.length===Math.min(suites.total_count,1),"unverified check-suite coverage");
 const path="commits/"+ref+"/check-runs?check_name=Merge%20Gate&filter=all&per_page="+pageSize;
 const checks=[],seen=new Set();
 let total;
 for(let page=1;page<=maxPages;page++){
  const data=api(path+"&page="+page);
  assert(Number.isSafeInteger(data?.total_count)&&data.total_count>=0&&data.total_count<=pageSize*maxPages&&Array.isArray(data.check_runs),"invalid or over-budget gate check collection");
  if(page===1)total=data.total_count;
  assert(data.total_count===total,"gate check count changed between pages");
  const expected=Math.min(pageSize,total-checks.length);
  assert(data.check_runs.length===expected,"incomplete gate check page");
  for(const check of data.check_runs){
   assert(check?.name==="Merge Gate"&&Number.isSafeInteger(check.id)&&check.id>0&&check.head_sha===ref&&!seen.has(check.id),"invalid, unrelated or duplicate gate check");
   seen.add(check.id);checks.push(check);
  }
  if(checks.length===total)break;
 }
 const result={total_count:total,check_runs:checks};
 complete(result,"check_runs");
 return result;
}

function checkFingerprint(payload){
 return JSON.stringify(complete(payload,"check_runs").map(x=>[x.id,x.name,x.head_sha,x.app?.id??null,x.check_suite?.id??null,x.status??null,x.conclusion??null]).sort((a,b)=>a[0]-b[0]));
}

function paginationSelfTest(){
 const ref="a".repeat(40),other="b".repeat(40),check=(id,extras={})=>({id,name:"Merge Gate",head_sha:ref,app:{id:15368},check_suite:{id:id+1000},status:"completed",conclusion:"success",...extras});
 const records=Array.from({length:203},(_,i)=>check(i+1));
 const mock=(list,overrides={})=>path=>{
  if(path==="commits/"+ref+"/check-suites?per_page=1")return overrides.suites??{total_count:1,check_suites:[{id:1}]};
  assert(path.startsWith("commits/"+ref+"/check-runs?check_name=Merge%20Gate&filter=all&per_page=100&page="),"incorrect or unfiltered API query");
  const page=Number(path.split("=").at(-1));
  if(overrides[page])return overrides[page](page);
  return {total_count:list.length,check_runs:list.slice((page-1)*100,page*100)};
 };
 const pack=items=>({total_count:items.length,check_runs:items});
 const cases=[
 ["zero checks",()=>assert(readGateChecks(mock([]),ref).total_count===0,"wrong zero total"),true],
 ["unrelated checks excluded server side",()=>{const raw=[...Array.from({length:150},(_,i)=>check(i+500,{name:"Unrelated"})),check(1)];const query=mock(raw.filter(x=>x.name==="Merge Gate"));assert(readGateChecks(query,ref).check_runs.length===1,"unrelated history leaked");},true],
 ["exact page boundary",()=>assert(readGateChecks(mock(records.slice(0,100)),ref).total_count===100,"wrong boundary"),true],
 ["multiple matching pages",()=>assert(readGateChecks(mock(records),ref).check_runs.length===203,"page missing"),true],
 ["other publisher later page retained",()=>assert(readGateChecks(mock([...records.slice(0,100),check(999,{app:{id:55}})]),ref).check_runs.at(-1).app.id===55,"publisher dropped"),true],
 ["later API failure",()=>readGateChecks(mock(records,{2:()=>{throw Error("API failed")}}),ref),false],
 ["later page truncated",()=>readGateChecks(mock(records,{2:()=>({total_count:203,check_runs:records.slice(100,199)})}),ref),false],
 ["duplicate across pages",()=>readGateChecks(mock(records,{2:()=>({total_count:203,check_runs:[records[0],...records.slice(101,200)]})}),ref),false],
 ["duplicate within page",()=>readGateChecks(mock([check(1),check(1)]),ref),false],
 ["changed count",()=>readGateChecks(mock(records,{2:()=>({total_count:204,check_runs:records.slice(100,200)})}),ref),false],
 ["wrong reference",()=>readGateChecks(mock([check(1,{head_sha:other})]),ref),false],
 ["unfiltered response",()=>readGateChecks(mock([check(1,{name:"Other"})]),ref),false],
 ["over budget",()=>readGateChecks(mock(Array.from({length:501},(_,i)=>check(i+1))),ref),false],
 ["suite coverage capped",()=>readGateChecks(mock(records,{suites:{total_count:1001,check_suites:[{id:1}]}}),ref),false],
 ["invalid suite inventory",()=>readGateChecks(mock(records,{suites:{total_count:3,check_suites:[]}}),ref),false],
 ["fingerprint insensitive to ordering",()=>assert(checkFingerprint(pack(records))===checkFingerprint(pack([...records].reverse())),"order-sensitive fingerprint"),true],
 ["fingerprint detects changed status",()=>assert(checkFingerprint(pack([check(1)]))===checkFingerprint(pack([check(1,{status:"in_progress",conclusion:null})])),"changed status"),false],
 ["fingerprint detects replaced successful competitor",()=>assert(checkFingerprint(pack([check(1),check(2)]))===checkFingerprint(pack([check(1),check(3)])),"changed competitor"),false],
 ["fingerprint detects changed publisher",()=>assert(checkFingerprint(pack([check(1)]))===checkFingerprint(pack([check(1,{app:{id:55}})])),"changed publisher"),false]
 ];
 let passed=0;
 for(const [name,fn,want] of cases){let ok=true;try{fn()}catch{ok=false}assert(ok===want,"pagination fixture mismatch: "+name);passed++}
 return passed;
}

function candidates(p,workflowId,runs,bounded=true){
 assert(Number.isSafeInteger(workflowId)&&workflowId>0,"invalid workflow identity");
 const matches=complete(runs,"workflow_runs").filter(x=>x.workflow_id===workflowId&&x.path===".github/workflows/build.yml"&&x.event==="pull_request"&&x.head_sha===p.head&&x.repository?.id===p.baseRepo&&x.head_repository?.id===p.headRepo);
 assert(matches.length>0&&(!bounded||matches.length<=20),"no bounded exact-head producer inventory");
 assert(matches.every(x=>Number.isSafeInteger(x.id)&&x.id>0&&Number.isSafeInteger(x.run_attempt)&&x.run_attempt>0&&Number.isSafeInteger(x.check_suite_id)&&x.check_suite_id>0),"invalid producer run identity");
 assert(new Set(matches.map(x=>x.id)).size===matches.length,"ambiguous run identity");
 return matches.sort((a,b)=>b.id-a.id);
}

function attemptJobs(run,payload){
 const jobs=complete(payload,"jobs");
 assert(jobs.length>0&&jobs.every(x=>x.run_id===run.id&&x.run_attempt===run.run_attempt),"mixed or missing run attempts");
 return jobs;
}

function chooseRun(p,merge,workflowId,runs,loadJobs){
 for(const run of candidates(p,workflowId,runs)){
  const jobs=loadJobs(run),list=attemptJobs(run,jobs);
  const anchors=list.filter(x=>x.name==="Head validation evidence");
  assert(anchors.length===1,"missing or ambiguous producer anchor job");
  const anchor=anchors[0],steps=anchor.steps||[];
  assert(anchor.head_sha===p.head&&anchor.status==="completed"&&anchor.conclusion==="success","producer anchor has not succeeded");
  const generic=steps.filter(x=>x.name==="Head validation anchor");
  const declared=steps.filter(x=>typeof x.name==="string"&&x.name.startsWith("Product identity PR-"));
  assert(generic.length===1&&declared.length===1,"missing or ambiguous composition marker");
  // Only an explicitly identified replay of this exact composition is excluded.
  if(generic[0].conclusion==="skipped"&&declared[0].conclusion==="skipped"&&declared[0].name===marker(p,merge,"edited",run.run_attempt))continue;
  const freshEdited=steps.filter(x=>x.name==="Fresh edited composition validation");
  const validFreshEdited=declared[0].name===marker(p,merge,"edited",run.run_attempt)&&freshEdited.length===1&&freshEdited[0].conclusion==="success";
  assert(declared[0].conclusion==="success"&&((generic[0].conclusion==="success"&&["opened","synchronize","reopened","ready_for_review"].some(action=>declared[0].name===marker(p,merge,action,run.run_attempt)))||(generic[0].conclusion==="skipped"&&validFreshEdited)),"latest candidate has no exact executed product identity");
  return {run,jobs};
 }
 throw Error("no exact canonical product producer");
}

function validateGate(p,run,jobs,headChecks,mergeChecks,appId){
 const j=attemptJobs(run,jobs);
 const gates=j.filter(x=>x.name==="Merge Gate");assert(gates.length===1,"missing or ambiguous canonical gate");
 const gate=gates[0];assert(Number.isSafeInteger(gate.id)&&gate.id>0&&gate.head_sha===p.head,"invalid gate identity");
 const all=complete(headChecks,"check_runs").concat(complete(mergeChecks,"check_runs"));
 const relevant=all.filter(x=>x.name==="Merge Gate");
 const bound=relevant.filter(x=>x.id===gate.id&&x.app?.id===appId&&x.check_suite?.id===run.check_suite_id&&x.head_sha===p.head);
 assert(bound.length===1&&bound[0].status===gate.status&&bound[0].conclusion===gate.conclusion,"gate check and job provenance disagree");
 assert(relevant.every(x=>x.app?.id===appId),"ambiguous required check publisher");
 const competing=relevant.filter(x=>x.id!==gate.id);
 if(run.status==="completed"){
  assert(run.conclusion==="success"&&gate.status==="completed"&&gate.conclusion==="success","canonical product validation did not succeed");
  assert(competing.every(x=>x.status==="completed"&&x.conclusion==="success"),"competing non-success gate checks prevent completed admission");
  return "COMPLETED_PRODUCT_PROOF";
 }
 assert(["queued","in_progress","waiting","pending","requested"].includes(run.status)&&run.conclusion==null,"unknown product run status");
 assert(["queued","in_progress","waiting","pending","requested"].includes(gate.status)&&gate.conclusion==null,"canonical pending gate not established");
 assert(competing.length===0,"competing gate checks prevent independent pending admission");
 return "PENDING_PRODUCT_GATE_OBSERVED";
}

function trustedBlob(base,other){assert(sha(base?.sha)&&base.type==="file"&&other?.type==="file"&&base.sha===other.sha,"producer authority differs from trusted base")}

function selfTest(){
 const H="a".repeat(40),B="b".repeat(40),M="c".repeat(40);
 const pr={number:42,head:{sha:H,repo:{id:2}},base:{sha:B,repo:{id:1},ref:"main"},draft:false,title:"safe title",state:"open",merge_commit_sha:M},e={action:"edited",pull_request:pr},commit={sha:M,parents:[{sha:B},{sha:H}]};
 const p=context(e,pr,M,commit,1),run={id:9,run_attempt:1,check_suite_id:8,workflow_id:7,path:".github/workflows/build.yml",event:"pull_request",head_sha:H,repository:{id:1},head_repository:{id:2},status:"completed",conclusion:"success"};
 const pack=(key,items)=>({total_count:items.length,[key]:items});
 const job={id:10,name:"Merge Gate",head_sha:H,run_id:9,run_attempt:1,status:"completed",conclusion:"success"};
 const anchor=(rr=run,pp=p,action="synchronize",result="success")=>({...job,id:11,name:"Head validation evidence",run_id:rr.id,run_attempt:rr.run_attempt,steps:[{name:"Head validation anchor",conclusion:result},{name:marker(pp,M,action,rr.run_attempt),conclusion:result}]});
 const check={id:10,name:"Merge Gate",head_sha:H,app:{id:15368},check_suite:{id:8},status:"completed",conclusion:"success"};
 const select=(rr=[run],load=x=>pack("jobs",[anchor(x)]))=>chooseRun(p,M,7,pack("workflow_runs",rr),load);
 const decide=(rr=run,jj=[job],cc=[check],mm=[])=>validateGate(p,rr,pack("jobs",jj),pack("check_runs",cc),pack("check_runs",mm),15368);
 const pending={...run,status:"in_progress",conclusion:null},pj={...job,status:"queued",conclusion:null},pc={...check,status:"queued",conclusion:null},newer={...run,id:12},failed={...run,id:13,conclusion:"failure"};
 const cases=[
 ["current context",()=>context(e,pr,M,commit,1),true],
 ["title race",()=>context(e,{...pr,title:"changed"},M,commit,1),false],
 ["base retarget",()=>context(e,{...pr,base:{...pr.base,ref:"other"}},M,commit,1),false],
 ["wrong parents",()=>context(e,pr,M,{...commit,parents:[{sha:H},{sha:B}]},1),false],
 ["draft race",()=>context(e,{...pr,draft:true},M,commit,1),false],
 ["fork identity",()=>select(),true],
 ["other PR",()=>select([run],x=>pack("jobs",[anchor(x,{...p,number:43})])),false],
 ["old base",()=>select([run],x=>pack("jobs",[anchor(x,{...p,base:"d".repeat(40)})])),false],
 ["same SHA different base ref",()=>select([run],x=>pack("jobs",[anchor(x,{...p,baseRef:"other"})])),false],
 ["draft producer",()=>select([run],x=>pack("jobs",[anchor(x,{...p,draft:true})])),false],
 ["other repository",()=>select([{...run,head_repository:{id:3}}]),false],
 ["other workflow",()=>select([{...run,workflow_id:8}]),false],
 ["truncated runs",()=>candidates(p,7,{total_count:2,workflow_runs:[run]}),false],
 ["newest matching failure retained",()=>assert(select([run,failed]).run.id===13,"failure skipped"),true],
 ["newer unknown blocks older success",()=>select([run,newer],x=>pack("jobs",x.id===12?[]:[anchor(x)])),false],
 ["explicit edited excluded",()=>assert(select([run,newer],x=>pack("jobs",[x.id===12?anchor(x,p,"edited","skipped"):anchor(x)])).run.id===9,"wrong producer"),true],
 ["wrong edited composition blocked",()=>select([run,newer],x=>pack("jobs",[x.id===12?anchor(x,{...p,number:99},"edited","skipped"):anchor(x)])),false],
 ["edited with success not canonical",()=>select([run],x=>pack("jobs",[anchor(x,p,"edited")])),false],
 ["wrong attempt marker",()=>select([{...run,run_attempt:2}],x=>pack("jobs",[{...anchor(run),run_attempt:x.run_attempt}])),false],
 ["missing marker",()=>select([run],x=>pack("jobs",[{...anchor(x),steps:[{name:"Head validation anchor",conclusion:"success"}]}])),false],
 ["failed marker",()=>select([run],x=>pack("jobs",[anchor(x,p,"synchronize","failure")])),false],
 ["duplicate marker",()=>select([run],x=>{let a=anchor(x);return pack("jobs",[{...a,steps:[...a.steps,a.steps[1]]}])}),false],
 ["trusted blob",()=>trustedBlob({type:"file",sha:B},{type:"file",sha:B}),true],
 ["modified authority",()=>trustedBlob({type:"file",sha:B},{type:"file",sha:H}),false],
 ["missing authority",()=>trustedBlob({type:"file",sha:B},{}),false],
 ["completed",()=>assert(decide()==="COMPLETED_PRODUCT_PROOF","wrong outcome"),true],
 ["completed with historical green",()=>decide(run,[job],[check,{...check,id:12}]),true],
 ["completed competing failure",()=>decide(run,[job],[check,{...check,id:12,conclusion:"failure"}]),false],
 ["completed competing pending",()=>decide(run,[job],[check,{...pc,id:12}]),false],
 ["completed competing skipped",()=>decide(run,[job],[check,{...check,id:12,conclusion:"skipped"}]),false],
 ["failed canonical",()=>decide({...run,conclusion:"failure"}),false],
 ["skipped gate",()=>decide(run,[{...job,conclusion:"skipped"}],[{...check,conclusion:"skipped"}]),false],
 ["mixed attempt",()=>decide(run,[{...job,run_attempt:2}]),false],
 ["wrong suite",()=>decide(run,[job],[{...check,check_suite:{id:99}}]),false],
 ["missing gate",()=>decide(run,[]),false],
 ["wrong app",()=>decide(run,[job],[{...check,app:{id:1}}]),false],
 ["pending observed",()=>assert(decide(pending,[pj],[pc])==="PENDING_PRODUCT_GATE_OBSERVED","wrong pending outcome"),true],
 ["pending old green",()=>decide(pending,[pj],[pc,{...check,id:11}]),false],
 ["pending merge check conflict",()=>decide(pending,[pj],[pc],[{...check,id:11,head_sha:M}]),false],
 ["pending no check",()=>decide(pending,[pj],[]),false],
 ["cancelled canonical",()=>decide({...run,conclusion:"cancelled"}),false],
 ["ambiguous jobs",()=>decide(run,[job,{...job,id:12}]),false],
 ["incomplete job collection",()=>validateGate(p,run,{total_count:2,jobs:[job]},pack("check_runs",[check]),pack("check_runs",[]),15368),false]
 ];let passed=0;for(const [name,fn,want] of cases){let ok=true;try{fn()}catch{ok=false}assert(ok===want,`fixture mismatch: ${name}`);passed++}return passed;
}
function integratedMarker(run,name){
 const m=/^Product identity PR-([1-9][0-9]*) BR-([^\x00-\x20\x7f]+) BASE-([0-9a-f]{40}) HEAD-([0-9a-f]{40}) MERGE-([0-9a-f]{40}) REPOS-([1-9][0-9]*)-([1-9][0-9]*) DRAFT-(true|false) ACTION-(opened|synchronize|reopened|ready_for_review|edited) ATTEMPT-([1-9][0-9]*)$/.exec(name);
 assert(m&&m[4]===run.head_sha&&Number(m[6])===run.repository.id&&Number(m[7])===run.head_repository.id&&Number(m[10])===run.run_attempt&&Number.isSafeInteger(Number(m[1])),"malformed producer composition marker");
 return m[9];
}
function stepConclusion(job,name){
 const steps=(job.steps||[]).filter(x=>x.name===name);
 assert(steps.length<=1,"ambiguous step "+name);
 return steps[0]?.conclusion;
}
class ProducerSuperseded extends Error {}
function olderProducer(run,currentId){
 if(run.id>=currentId)throw new ProducerSuperseded("newer producer identity not established or supersedes this replay");
}
function integratedInventory(p,workflowId,inventory){
 return candidates(p,workflowId,inventory,false);
}
const mandatoryProduct=["Build","Test","Inspect code","Verify plugin","Dependency Review","Dependency submission PR validation"];
function producerDisposition(run,jobs,anchor,action,generic,declared){
 assert(jobs.every(x=>x.status==="completed"),"terminal run contains unfinished job");
 const named=n=>{const found=jobs.filter(x=>x.name===n);assert(found.length===1,"missing or ambiguous "+n);return found[0]};
 const product=mandatoryProduct.map(named),metadata=named("PR Metadata Safety"),gate=named("Merge Gate");
 const admitted=stepConclusion(anchor,"Metadata replay evidence admitted"),freshEdited=stepConclusion(anchor,"Fresh edited composition validation");
 const genericSkipped=generic[0].conclusion==="skipped",identitySkipped=declared[0].conclusion==="skipped";
 // A trusted explicit stale-title stop before product execution is not product
 // evidence. Continue examining older matching producers before choosing fresh.
 const earlyTitleStale=stepConclusion(anchor,"Reject superseded title before product validation")==="failure";
 const earlyProducerSuperseded=stepConclusion(anchor,"Reject superseded producer before product validation")==="failure";
 if(action==="edited"&&genericSkipped&&identitySkipped&&anchor.conclusion==="failure"&&
    stepConclusion(anchor,"Resolve integrated metadata replay")==="success"&&
    ((earlyTitleStale&&!earlyProducerSuperseded)||(earlyProducerSuperseded&&!earlyTitleStale&&metadata.conclusion==="success"))&&
    freshEdited==="skipped"&&admitted==="skipped"&&run.conclusion==="failure"&&gate.conclusion==="failure"&&
    product.every(x=>x.conclusion==="skipped")&&jobs.every(x=>x.id===anchor.id||x.id===gate.id||x.id===metadata.id||
      (x.name==="java-lts / resolve"?x.conclusion==="success":x.conclusion==="skipped"))){
  return {kind:"recovered",product,metadata,gate,nonMetadataOK:false,titleGuardFailed:false,finalTitleStale:false};
 }
 const nonMetadataOK=jobs.every(x=>["success","skipped"].includes(x.conclusion)||x.id===metadata.id||x.id===gate.id);
 const titleGuardFailed=metadata.conclusion==="failure"&&
   stepConclusion(metadata,"Verify canonical squash metadata policy")==="success"&&
   stepConclusion(metadata,"Reject squash-title CI-skip directives")==="failure";
 const finalTitleStale=metadata.conclusion==="success"&&gate.conclusion==="failure"&&
   stepConclusion(gate,"Require every authoritative component")==="success"&&
   stepConclusion(gate,"Recheck edited PR identity before gate completion")==="success"&&
   stepConclusion(gate,"Reject superseded title at gate completion")==="failure";
 const finalProducerSuperseded=metadata.conclusion==="success"&&gate.conclusion==="failure"&&
   stepConclusion(gate,"Require every authoritative component")==="success"&&
   stepConclusion(gate,"Revalidate admitted producer before gate completion")==="success"&&
   stepConclusion(gate,"Recheck edited PR identity before gate completion")==="success"&&
   ["skipped","success"].includes(stepConclusion(gate,"Require revalidated replay producer"))&&
   stepConclusion(gate,"Reject superseded title at gate completion")==="skipped"&&
   stepConclusion(gate,"Reject superseded producer at gate completion")==="failure";
 if(action==="edited"&&genericSkipped&&identitySkipped&&admitted==="success"){
  assert(anchor.conclusion==="success"&&nonMetadataOK&&product.every(x=>x.conclusion==="success"),"prior replay contains failed or incomplete component evidence");
  assert((run.conclusion==="success"&&metadata.conclusion==="success"&&gate.conclusion==="success")||
    (run.conclusion==="failure"&&gate.conclusion==="failure"&&(titleGuardFailed||finalTitleStale||finalProducerSuperseded)),"prior replay failed outside verified non-product recovery");
  return {kind:run.conclusion==="failure"?"recovered":"replay",product,metadata,gate,nonMetadataOK,titleGuardFailed,finalTitleStale};
 }

 return {kind:"source",product,metadata,gate,nonMetadataOK,titleGuardFailed,finalTitleStale};
}

function integratedPick(p,merge,workflowId,inventory,loadJobs,currentId){
 const list=integratedInventory(p,workflowId,inventory);
 assert(list.some(x=>x.id===currentId),"current producer inventory missing");
 // Preserve newest-first disposition ordering across the replay limit.
 // If no non-success or newer candidate remains, the remaining successful
 // history is not needed for fresh proof. Otherwise inspect a bounded prefix,
 // including successful records which might supersede an older failure.
 const overBudget=list.length>20;
 const older=list.filter(run=>run.id!==currentId);
 const needsInspection=run=>run.id>currentId||run.status!=="completed"||run.conclusion!=="success";
 const lastRequired=older.findLastIndex(needsInspection);
 const scan=overBudget?older.slice(0,lastRequired+1):older;
 let needsFresh=overBudget;
 for(const [index,run] of scan.entries()){
  assert(index<20,"over-budget disposition classification limit exceeded");
  const pending=run.status!=="completed";
  if(pending)assert(["queued","in_progress","waiting","pending","requested"].includes(run.status)&&run.conclusion==null,"unknown pending producer status");
  const payload=loadJobs(run);
  const inventoryJobs=complete(payload,"jobs");
  // A completed first-attempt cancellation with a complete empty job
  // inventory supplies no product proof. Never ignore partially executed
  // cancellations or a cancelled rerun of a possibly failed earlier attempt.
  if(!pending&&run.conclusion==="cancelled"&&run.run_attempt===1&&inventoryJobs.length===0){
   olderProducer(run,currentId);
   needsFresh=true;continue;
  }
  if(pending&&inventoryJobs.length===0){
   olderProducer(run,currentId);
   return {kind:"wait"};
  }
  const jobs=attemptJobs(run,payload);
  const anchors=jobs.filter(x=>x.name==="Head validation evidence");
  if(anchors.length===0&&pending){
   olderProducer(run,currentId);
   return {kind:"wait"};
  }
  assert(anchors.length===1,"missing or ambiguous producer anchor");
  const anchor=anchors[0],steps=anchor.steps||[];
  assert(anchor.head_sha===p.head,"anchor head mismatch");
  if(anchor.status!=="completed"){
   assert(pending,"inconsistent producer identity");
   olderProducer(run,currentId);
   return {kind:"wait"};
  }
  const generic=steps.filter(x=>x.name==="Head validation anchor");
  const declared=steps.filter(x=>typeof x.name==="string"&&x.name.startsWith("Product identity PR-"));
  if(generic.length===0&&declared.length===0&&!pending&&run.conclusion==="success"){
   olderProducer(run,currentId);
   continue;
  }
  assert(generic.length===1&&declared.length===1,"ambiguous or incomplete producer identity");
  const action=integratedMarker(run,declared[0].name);
  if(declared[0].name!==marker(p,merge,action,run.run_attempt))continue;
  olderProducer(run,currentId);
  if(pending)return {kind:"wait"};
  assert(jobs.every(x=>x.status==="completed"),"terminal run contains unfinished job");
  const disposition=producerDisposition(run,jobs,anchor,action,generic,declared);
  if(disposition.kind!=="source"){
   if(disposition.kind==="recovered")needsFresh=true;
   continue;
  }
  const {product,metadata,gate,nonMetadataOK,titleGuardFailed,finalTitleStale}=disposition;
  const genericSkipped=generic[0].conclusion==="skipped";
  const freshEdited=stepConclusion(anchor,"Fresh edited composition validation");
  const sourceAnchor=action!=="edited"&&generic[0].conclusion==="success";
  const editAnchor=action==="edited"&&genericSkipped&&freshEdited==="success";
  assert((sourceAnchor||editAnchor)&&declared[0].conclusion==="success"&&anchor.conclusion==="success","matching composition producer anchor did not succeed");
  // Resolver success alone is not admission (it can fall back to FULL).
  // The explicit positive marker follows validated trusted proof output.
  const replacementTitleOnly=action==="synchronize"&&sourceAnchor&&
    stepConclusion(anchor,"Resolve replacement-HEAD product evidence")==="success"&&
    stepConclusion(anchor,"Verified replacement product evidence admitted")==="success"&&
    product.slice(0,5).every(x=>x.conclusion==="skipped")&&product[5].conclusion==="success"&&
    jobs.filter(x=>x.name.startsWith("Native Runtime Evidence /")||x.name.startsWith("Starter Driver E2E /")).every(x=>x.conclusion==="skipped");
  // Isolated title-only failures may cause full fresh validation, never reuse.
  if(run.conclusion==="failure"&&gate.conclusion==="failure"&&nonMetadataOK&&
     ((titleGuardFailed&&(product.every(x=>x.conclusion==="success")||replacementTitleOnly))||
      (finalTitleStale&&product.every(x=>x.conclusion==="success"))))return {kind:"fresh"};
  assert(run.conclusion==="success"&&metadata.conclusion==="success"&&gate.conclusion==="success","matching composition validation failed");
  assert(product.every(x=>["success","skipped"].includes(x.conclusion)),"invalid product conclusion");
  if(action==="ready_for_review"||product.some(x=>x.conclusion==="skipped"))return {kind:"fresh"};
  assert(product.every(x=>x.conclusion==="success"),"required product component did not succeed");
  return needsFresh?{kind:"fresh"}:{kind:"reuse",run,gate};
 }
 return {kind:"fresh"};
}

function verifiedForeignComposition(p,merge,run,jobs){
 const anchors=jobs.filter(x=>x.name==="Head validation evidence");
 if(anchors.length!==1)return false;
 const anchor=anchors[0],steps=anchor.steps||[];
 if(anchor.head_sha!==p.head||anchor.status!=="completed"||anchor.conclusion!=="success")return false;
 const generic=steps.filter(x=>x.name==="Head validation anchor");
 const declared=steps.filter(x=>typeof x.name==="string"&&x.name.startsWith("Product identity PR-"));
 if(generic.length!==1||declared.length!==1||declared[0].conclusion!=="success")return false;
 const action=integratedMarker(run,declared[0].name);
 const executed=action==="edited"?generic[0].conclusion==="skipped"&&stepConclusion(anchor,"Fresh edited composition validation")==="success":generic[0].conclusion==="success";
 if(!executed||declared[0].name===marker(p,merge,action,run.run_attempt))return false;
 const associations=run.pull_requests;
 if(!Array.isArray(associations)||associations.length!==1)return false;
 const pr=associations[0];
 if(!Number.isSafeInteger(pr.number)||!sha(pr.base?.sha)||typeof pr.base?.ref!=="string"||
    pr.head?.sha!==p.head||pr.head?.repo?.id!==p.headRepo||pr.base?.repo?.id!==p.baseRepo)return false;
 // The run association proves a different PR or different target identity,
 // not just a different claimed draft/merge state in an opaque step name.
 const sameTarget=pr.number===p.number&&pr.base.sha===p.base&&pr.base.ref===p.baseRef;
 if(sameTarget)return false;
 const expectedPrefix=`Product identity PR-${pr.number} BR-${pr.base.ref} BASE-${pr.base.sha} HEAD-${p.head} MERGE-`;
 return declared[0].name.startsWith(expectedPrefix);
}

// A completed first-attempt pre-product producer supersession is not a
// failed product check. A later exact successful producer can supersede
// that stop without forcing fresh work forever on the same HEAD.
function verifiedPreProductStop(p,merge,run,jobs,gate){
 if(run.run_attempt!==1||run.status!=="completed"||run.conclusion!=="failure"||
    gate.conclusion!=="failure"||gate.head_sha!==p.head||
    stepConclusion(gate,"Require every authoritative component")!=="failure")return false;
 const associations=run.pull_requests;
 if(!Array.isArray(associations)||associations.length!==1)return false;
 const pr=associations[0];
 if(pr.number!==p.number||pr.head?.sha!==p.head||pr.head?.repo?.id!==p.headRepo||
    pr.base?.sha!==p.base||pr.base?.ref!==p.baseRef||pr.base?.repo?.id!==p.baseRepo)return false;
 const anchors=jobs.filter(x=>x.name==="Head validation evidence");
 if(anchors.length!==1)return false;
 const anchor=anchors[0],steps=anchor.steps||[];
 const generic=steps.filter(x=>x.name==="Head validation anchor");
 const declared=steps.filter(x=>typeof x.name==="string"&&x.name.startsWith("Product identity PR-"));
 if(anchor.head_sha!==p.head||generic.length!==1||declared.length!==1||
    declared[0].name!==marker(p,merge,"edited",1)||integratedMarker(run,declared[0].name)!=="edited"||
    stepConclusion(anchor,"Reject superseded producer before product validation")!=="failure"||
    stepConclusion(anchor,"Reject superseded title before product validation")!=="skipped")return false;
 // Reuse the complete disposition classifier; no proof from a stopped run.
 return producerDisposition(run,jobs,anchor,"edited",generic,declared).kind==="recovered";
}

function integratedBind(p,decision,headChecks,mergeChecks,appId,inventory=[],loadJobs,currentId,currentAttempt,merge,loadHistoricalGate){
 const {run,gate}=decision;
 assert(Number.isSafeInteger(gate.id)&&gate.id>0&&gate.head_sha===p.head,"invalid canonical gate identity");
 const all=complete(headChecks,"check_runs").concat(complete(mergeChecks,"check_runs"));
 const relevant=all.filter(x=>x.name==="Merge Gate");
 assert(relevant.every(x=>x.app?.id===appId),"ambiguous required check publisher");
 assert(new Set(relevant.map(x=>x.id)).size===relevant.length,"duplicate required check identity");
 const bound=relevant.filter(x=>x.id===gate.id&&x.app?.id===appId&&x.check_suite?.id===run.check_suite_id&&x.head_sha===p.head);
 assert(bound.length===1&&bound[0].status==="completed"&&bound[0].conclusion==="success","canonical gate check missing or inconsistent");
 let fresh=false,classified=0;
 for(const check of relevant.filter(x=>x.id!==gate.id)){
  if(check.status==="completed"&&check.conclusion==="success")continue;
  assert(++classified<=gateLimits.maxCompetitors,"competing gate classification limit exceeded");
  assert(check.head_sha===p.head||check.head_sha===merge,"competing gate reference mismatch");
  const matches=inventory.filter(x=>x.check_suite_id===check.check_suite?.id);
  assert(matches.length===1&&typeof loadJobs==="function","unbound non-success competing gate");
  const candidate=matches[0],jobs=attemptJobs(candidate,loadJobs(candidate));
  const gates=jobs.filter(x=>x.name==="Merge Gate");
  assert(gates.length===1,"missing or ambiguous competing gate");
  // A suite can retain checks from previous attempts. Bind a historical job
  // by its own ID and immutable attempt, not by the latest attempt's job ID.
  const historical=gates[0].id!==check.id;
  let competing=gates[0],competingRun=candidate;
  if(historical){
   assert(check.status==="completed"&&typeof loadHistoricalGate==="function","unbound historical gate");
   const prior=loadHistoricalGate(candidate,check);
   competing=prior.job;competingRun=prior.run;
   assert(competingRun.id===candidate.id&&competingRun.check_suite_id===candidate.check_suite_id&&
     competingRun.workflow_id===candidate.workflow_id&&competingRun.head_sha===p.head&&
     competingRun.repository?.id===p.baseRepo&&competingRun.head_repository?.id===p.headRepo&&
     competingRun.path===candidate.path&&competingRun.event==="pull_request"&&
     Number.isSafeInteger(competingRun.run_attempt)&&competingRun.run_attempt>0&&competingRun.run_attempt<candidate.run_attempt&&
     competingRun.status==="completed"&&competingRun.conclusion!=null,"invalid historical competing attempt");
  }
  assert(competing.name==="Merge Gate"&&competing.id===check.id&&competing.run_id===competingRun.id&&
    competing.run_attempt===competingRun.run_attempt&&competing.head_sha===check.head_sha&&
    competing.status===check.status&&competing.conclusion===check.conclusion,"competing gate attempt or check mismatch");
  const pending=["queued","in_progress","waiting","pending","requested"].includes(check.status)&&check.conclusion==null;
  if(candidate.id===currentId&&!historical){
   assert(candidate.run_attempt===currentAttempt&&candidate.status!=="completed"&&candidate.conclusion==null&&pending,"invalid current replay gate");
   continue;
  }
  // Older non-success gates normally force fresh proof. Only an exact
  // first-attempt pre-product supersession superseded by a later successful
  // source gate can be excluded as a verified non-product stop.
  const ended=Date.parse(competing.completed_at),started=Date.parse(gate.started_at);
  const older=candidate.id<run.id||(candidate.id===run.id&&competingRun.run_attempt<run.run_attempt);
  const terminal=candidate.status==="completed"&&competingRun.status==="completed"&&check.status==="completed"&&
    ["failure","cancelled","timed_out","action_required","neutral","skipped","stale","startup_failure"].includes(check.conclusion)&&Number.isFinite(ended);
  assert(terminal,"unresolved non-success competing gate");
  if(!historical&&candidate.id<run.id&&Number.isFinite(started)&&ended<=started&&
     verifiedPreProductStop(p,merge,competingRun,jobs,competing))continue;
  const foreign=!(older&&Number.isFinite(started)&&ended<=started)&&verifiedForeignComposition(p,merge,competingRun,
    historical?attemptJobs(competingRun,loadJobs(competingRun)):jobs);
  assert((older&&Number.isFinite(started)&&ended<=started)||foreign,"unresolved non-success competing gate");
  fresh=true;
 }
 return fresh?"fresh":"reuse";
}

// Only a strict extension by newer canonical runs is a recoverable inventory
// supersession. Verified foreign compositions do not supersede this PR.
// Changed/missing existing records remain ordinary failures.
function verifyFinalInventory(before,after,p,workflowId,currentId,readContext,selected,loadJobs,merge){
 const rows=inventory=>integratedInventory(p,workflowId,inventory).map(x=>[x.id,x.run_attempt,x.status,x.conclusion,x.check_suite_id]);
 const a=rows(before),b=rows(after);
 if(JSON.stringify(a)===JSON.stringify(b))return;
 const known=new Map(a.map(x=>[x[0],JSON.stringify(x)]));
 const retained=b.filter(x=>known.has(x[0]));
 const added=b.filter(x=>!known.has(x[0]));
 const changed=retained.filter(x=>known.get(x[0])!==JSON.stringify(x));
 if(selected&&added.length===0&&retained.length===a.length&&changed.length===1&&changed[0][0]===selected.id){
  const observed=integratedInventory(p,workflowId,after).find(x=>x.id===selected.id);
  verifyAttemptAdvance(selected,observed,loadJobs,readContext);
 }
 if(retained.length===a.length&&retained.every(x=>known.get(x[0])===JSON.stringify(x))&&
    added.length>0&&added.every(x=>x[0]>currentId&&(
      (["queued","in_progress","waiting","pending","requested"].includes(x[2])&&x[3]==null)||
      (x[2]==="completed"&&["success","failure","cancelled","timed_out","action_required","neutral","skipped","stale","startup_failure"].includes(x[3]))))){
  readContext();
  assert(added.length<=gateLimits.maxCompetitors,"newer producer classification limit exceeded");
  // A different PR association alone is not executed composition proof.
  // Unknown, pending without proof, or matching producers still stop replay.
  const records=new Map(integratedInventory(p,workflowId,after).map(run=>[run.id,run]));
  if(typeof loadJobs==="function"&&sha(merge)&&added.every(row=>{
   const run=records.get(row[0]);
   const jobs=complete(loadJobs(run),"jobs");
   assert(jobs.every(job=>job.run_id===run.id&&job.run_attempt===run.run_attempt),"mixed newer run attempts");
   return verifiedForeignComposition(p,merge,run,jobs);
  })){
   readContext();
   return;
  }
  throw new ProducerSuperseded("newer matching or unverified producer appeared during final inventory read");
 }
 throw Error("producer inventory changed without verified supersession");
}

function historicalGateLoader(api){
 const cache=new Map();
 return (candidate,check)=>{
  const key=JSON.stringify([candidate.id,candidate.run_attempt,candidate.check_suite_id,check.id]);
  if(cache.has(key))return cache.get(key);
  const job=api("actions/jobs/"+check.id);
  assert(job.id===check.id&&job.run_id===candidate.id&&Number.isSafeInteger(job.run_attempt)&&
    job.run_attempt>0&&job.run_attempt<candidate.run_attempt&&job.status==="completed","unverified historical gate job");
  const run=api("actions/runs/"+candidate.id+"/attempts/"+job.run_attempt);
  const result={run,job};cache.set(key,result);return result;
 };
}

function sameRunIdentity(a,b){
 return ["id","check_suite_id","workflow_id","path","event","head_sha"].every(k=>a[k]===b[k])&&
  a.repository?.id===b.repository?.id&&a.head_repository?.id===b.head_repository?.id;
}
function verifyAttemptAdvance(prior,live,loadJobs,readContext){
 assert(sameRunIdentity(prior,live)&&prior.status==="completed"&&prior.conclusion==="success"&&
   Number.isSafeInteger(live.run_attempt)&&live.run_attempt>prior.run_attempt,"unverified producer attempt advance");
 const pending=["queued","in_progress","waiting","pending","requested"].includes(live.status)&&live.conclusion==null;
 assert(pending||(live.status==="completed"&&live.conclusion==="success"),"advanced producer has failed or unknown outcome");
 const jobs=complete(loadJobs(live),"jobs");
 assert((pending||jobs.length>0)&&jobs.every(j=>j.run_id===live.id&&j.run_attempt===live.run_attempt&&
   (j.status==="completed"?["success","skipped"].includes(j.conclusion):pending&&["queued","in_progress","waiting","pending","requested"].includes(j.status)&&j.conclusion==null)),
   "advanced producer has failed or unverified job evidence");
 readContext();
 throw new ProducerSuperseded("verified producer attempt advanced");
}
function verifyReplayDecision(decision,runId,attempt){
 assert(decision.kind==="reuse"&&decision.run.id===runId&&decision.run.run_attempt===attempt,"saved replay producer superseded or no longer successful");
}
class SupersededTitle extends Error {}
function integratedContext(event,live,merge,commit,repo,recheck=false){
 // Validate every non-title identity field and ordered parents before
 // classifying supersession. The gate performs its own last title comparison.
 assert(typeof live?.title==="string"&&typeof event.pull_request?.title==="string","invalid title identity");
 const p=context(event,{...live,title:event.pull_request.title},merge,commit,repo);
 if(live.title!==p.title)throw new SupersededTitle("title changed during replay validation");
 return p;
}
function selectWithCurrentTitle(select,readContext){
 try{return select()}catch(err){
  // Only newer-run supersession permits this diagnostic. A stale-title
  // verdict requires a fresh verified identity read, not the exception text.
  if(err instanceof ProducerSuperseded)readContext();
  throw err;
 }
}
// Shared GITHUB_TOKEN quota: reserve headroom for other workflows and final
// consistency checks. This is a per-invocation bound, not a reservation of the
// repository-wide quota; API errors or concurrent exhaustion still fail closed.
// Four check inventories; each competitor may require a current job
// collection, historical job+attempt, and historical attempt jobs. Reserve a
// second mutable current read plus context/inventory/live/advance reads and
// one bounded job collection per newly observed producer plus identity recheck.
const terminalReserve=4*(1+gateLimits.maxPages)+6*gateLimits.maxCompetitors+13;
// Keep the same one-hour wait horizon at a lower query cadence so the
// terminal reserve does not consume the normal pending-producer wait budget.
const replayBudget={maxRequests:420,sharedHeadroom:100,terminalReserve,maxPolls:80,pollSeconds:45};
function budgetedApi(fetch,remaining){
 assert(Number.isSafeInteger(remaining)&&remaining>=0,"invalid shared API rate limit");
 const limit=Math.min(replayBudget.maxRequests,Math.max(0,remaining-replayBudget.sharedHeadroom));
 let used=0,terminal=false;
 const call=path=>{
  assert(used<(terminal?limit:limit-replayBudget.terminalReserve),"metadata replay API budget exhausted");
  used++;
  return fetch(path);
 };
 call.finalize=()=>{terminal=true};
 return call;
}
function attemptLoader(api){
 const done=new Map();
 return run=>{
  const key=JSON.stringify([run.id,run.run_attempt,run.check_suite_id,run.status,run.conclusion]);
  if(run.status==="completed"&&done.has(key))return done.get(key);
  const data=api("actions/runs/"+run.id+"/attempts/"+run.run_attempt+"/jobs?per_page=100");
  // Validate completeness and identity before retaining immutable terminal
  // observations. Pending attempts are always re-read.
  const jobs=complete(data,"jobs");
  assert(jobs.every(job=>job.run_id===run.id&&job.run_attempt===run.run_attempt),"mixed run attempts");
  if(run.status==="completed"){
   assert(jobs.every(job=>job.status==="completed"),"terminal run contains unfinished job");
   done.set(key,data);
  }
  return data;
 };
}
function verifyAdmittedAdvance(p,merge,workflowId,currentId,current,observed,admittedAttempt,api,load,readContext){
 const prior=api("actions/runs/"+observed.id+"/attempts/"+admittedAttempt);
 assert(sameRunIdentity(prior,observed)&&prior.run_attempt===admittedAttempt,"unverified admitted attempt");
 const old=integratedPick(p,merge,workflowId,{total_count:2,workflow_runs:[current,prior]},load,currentId);
 verifyReplayDecision(old,observed.id,admittedAttempt);
 verifyAttemptAdvance(prior,observed,load,readContext);
}
function integratedMain(policyPath,recheck=false,finalOnly=false){
 const event=JSON.parse(fs.readFileSync(process.env.GITHUB_EVENT_PATH,"utf8")),repo=process.env.GITHUB_REPOSITORY,merge=process.env.GITHUB_SHA,currentId=Number(process.env.GITHUB_RUN_ID);
 assert(/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repo)&&sha(merge)&&Number.isSafeInteger(currentId)&&currentId>0,"invalid replay execution identity");
 const ghApi=path=>JSON.parse(execFileSync("gh",["api",path],{encoding:"utf8",maxBuffer:16*1024*1024}));
 const api=budgetedApi(suffix=>ghApi("repos/"+repo+"/"+suffix),ghApi("rate_limit")?.resources?.core?.remaining);
 const commit=api("git/commits/"+merge);
 const readContext=()=>integratedContext(event,api("pulls/"+event.pull_request.number),merge,commit,event.repository.id,recheck);
 const p=readContext(),changes=event.changes;
 assert(event.action==="edited"&&!p.draft&&p.headRepo===p.baseRepo&&changes&&typeof changes==="object"&&!Array.isArray(changes)&&Object.keys(changes).length>0&&Object.keys(changes).every(x=>x==="title"||x==="body"),"not an eligible metadata edit");
 const policy=JSON.parse(fs.readFileSync(policyPath,"utf8")),appId=policy.actions_integration_id;
 assert(Number.isSafeInteger(appId)&&appId>0,"invalid trusted Actions publisher");
 const wf=api("actions/workflows/build.yml");
 assert(wf.path===".github/workflows/build.yml","canonical workflow path mismatch");
 const runsPath="actions/runs?event=pull_request&head_sha="+p.head+"&per_page=100";
 const load=attemptLoader(api),loadHistorical=historicalGateLoader(api);
 const currentAttempt=Number(process.env.GITHUB_RUN_ATTEMPT);
 assert(Number.isSafeInteger(currentAttempt)&&currentAttempt>0,"invalid replay execution attempt");
 const admittedRun=Number(process.env.REPLAY_RUN_ID),admittedAttempt=Number(process.env.REPLAY_RUN_ATTEMPT);
 if(recheck)assert(Number.isSafeInteger(admittedRun)&&admittedRun>0&&Number.isSafeInteger(admittedAttempt)&&admittedAttempt>0,"invalid saved replay identity");
 if(finalOnly){
  api.finalize();
  const observed=api("actions/runs/"+admittedRun);
  const current=api("actions/runs/"+currentId);
  const list=integratedInventory(p,wf.id,{total_count:2,workflow_runs:[current,observed]});
  assert(list.length===2&&observed.id===admittedRun&&current.id===currentId&&current.run_attempt===currentAttempt&&admittedRun<currentId,"invalid final producer identity");
  if(observed.run_attempt>admittedAttempt)verifyAdmittedAdvance(p,merge,wf.id,currentId,current,observed,admittedAttempt,api,load,readContext);
  assert(observed.run_attempt===admittedAttempt&&observed.status==="completed"&&observed.conclusion==="success","final producer attempt changed");
  readContext();
  console.log("producer_revalidated=true");return;
 }
 for(let attempt=0;attempt<(recheck?1:replayBudget.maxPolls);attempt++){
  readContext();
  const inventory=api(runsPath);
  if(recheck){
   const list=integratedInventory(p,wf.id,inventory);
   const observed=list.find(x=>x.id===admittedRun);
   if(observed&&observed.run_attempt>admittedAttempt){
    const current=list.find(x=>x.id===currentId);
    assert(current,"current replay missing");
    verifyAdmittedAdvance(p,merge,wf.id,currentId,current,observed,admittedAttempt,api,load,readContext);
   }
  }
  const decision=selectWithCurrentTitle(()=>integratedPick(p,merge,wf.id,inventory,load,currentId),readContext);
  if(recheck)verifyReplayDecision(decision,admittedRun,admittedAttempt);
  if(decision.kind==="wait"){execFileSync("sleep",[String(replayBudget.pollSeconds)]);continue}
  api.finalize();
  if(decision.kind==="fresh"){readContext();verifyFinalInventory(inventory,api(runsPath),p,wf.id,currentId,readContext,undefined,load,merge);console.log("metadata_replay=false");return}
  const hc=readGateChecks(api,p.head),mc=readGateChecks(api,merge);
  const gateDisposition=integratedBind(p,decision,hc,mc,appId,integratedInventory(p,wf.id,inventory),load,currentId,currentAttempt,merge,loadHistorical);
  readContext();
  const currentInventory=api(runsPath);
  verifyFinalInventory(inventory,currentInventory,p,wf.id,currentId,readContext,decision.run,load,merge);
  const live=api("actions/runs/"+decision.run.id);
  assert(sameRunIdentity(decision.run,live),"canonical run identity changed");
  if(live.run_attempt>decision.run.run_attempt)verifyAttemptAdvance(decision.run,live,load,readContext);
  assert(live.run_attempt===decision.run.run_attempt&&live.status==="completed"&&live.conclusion==="success","canonical attempt changed");
  const h2=readGateChecks(api,p.head),m2=readGateChecks(api,merge);
  assert(checkFingerprint(hc)===checkFingerprint(h2)&&checkFingerprint(mc)===checkFingerprint(m2),"gate inventory changed");
  assert(gateDisposition===integratedBind(p,decision,h2,m2,appId,integratedInventory(p,wf.id,currentInventory),load,currentId,currentAttempt,merge,loadHistorical),"competing gate disposition changed");
  if(gateDisposition==="fresh"){
   assert(!recheck,"competing non-success gate appeared after replay admission");
   console.log("metadata_replay=false");return;
  }
  if(recheck)console.log("producer_revalidated=true");
  else console.log("metadata_replay=true\nreplay_run_id="+decision.run.id+"\nreplay_run_attempt="+decision.run.run_attempt);
  return
 }
 throw Error("Timed out awaiting exact-composition producer");
}

function readyFastDecision(p,merge,run,jobs,expectedJob){
 assert(["Build","Test"].includes(expectedJob),"unknown Fast component");
 assert(run.status==="completed"&&jobs.every(j=>j.status==="completed"&&j.run_id===run.id&&j.run_attempt===run.run_attempt),"unverified Fast attempt");
 const anchors=jobs.filter(x=>x.name==="Head validation evidence");
 assert(anchors.length===1&&anchors[0].head_sha===p.head,"missing or ambiguous Fast producer anchor");
 const anchor=anchors[0],steps=anchor.steps||[];
 const generic=steps.filter(x=>x.name==="Head validation anchor");
 const declared=steps.filter(x=>typeof x.name==="string"&&x.name.startsWith("Product identity PR-"));
 if(run.conclusion==="success"&&(generic.length===0||declared.length===0))return "fresh";
 assert(generic.length===1&&declared.length===1,"unverified Fast composition marker");
 const action=integratedMarker(run,declared[0].name);
 const matching=declared[0].name===marker(p,merge,action,run.run_attempt);
 const matchingDraft=declared[0].name===marker({...p,draft:true},merge,action,run.run_attempt);
 if(run.conclusion!=="success"){
  assert(matching&&run.conclusion==="failure","failed prior Fast producer is not verified recoverable");
  assert(producerDisposition(run,jobs,anchor,action,generic,declared).kind==="recovered","failed prior Fast producer is not an isolated replay stop");
  return "recovered";
 }
 if(!matching&&!matchingDraft)return "fresh";
 if(action==="edited"||action==="ready_for_review"||generic[0].conclusion!=="success"||declared[0].conclusion!=="success"||anchor.conclusion!=="success")return "fresh";
 const proof=jobs.filter(x=>x.name===expectedJob);
 assert(proof.length===1&&proof[0].head_sha===p.head&&proof[0].conclusion==="success","canonical Fast component failed or missing");
 return "reuse";
}
function readyFastMain(expectedJob){
 const event=JSON.parse(fs.readFileSync(process.env.GITHUB_EVENT_PATH,"utf8")),repo=process.env.GITHUB_REPOSITORY,merge=process.env.GITHUB_SHA,currentId=Number(process.env.GITHUB_RUN_ID);
 assert(/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repo)&&sha(merge)&&Number.isSafeInteger(currentId)&&currentId>0,"invalid Fast execution identity");
 const api=path=>JSON.parse(execFileSync("gh",["api","repos/"+repo+"/"+path],{encoding:"utf8",maxBuffer:16*1024*1024}));
 const commit=api("git/commits/"+merge),readContext=()=>context(event,api("pulls/"+event.pull_request.number),merge,commit,event.repository.id);
 const p=readContext();
 assert(event.action==="ready_for_review"&&!p.draft&&p.headRepo===p.baseRepo,"invalid Fast event");
 const wf=api("actions/workflows/build.yml");
 assert(wf.path===".github/workflows/build.yml","canonical Fast workflow mismatch");
 const runsPath="actions/runs?event=pull_request&head_sha="+p.head+"&per_page=100",load=attemptLoader(api);
 for(let i=0;i<60;i++){
  const inventory=api(runsPath),list=integratedInventory(p,wf.id,inventory);
  assert(list.some(x=>x.id===currentId),"current Fast run missing");
  const prior=list.find(x=>x.id!==currentId);
  if(!prior||prior.status!=="completed"){
   if(prior)assert(["queued","in_progress","waiting","pending","requested"].includes(prior.status)&&prior.conclusion==null,"unknown pending Fast producer");
   execFileSync("sleep",["5"]);continue;
  }
  assert(prior.id<currentId,"newer Fast producer supersedes current run");
  const jobs=attemptJobs(prior,load(prior)),disposition=readyFastDecision(p,merge,prior,jobs,expectedJob);
  if(disposition==="recovered"){
   // The shared selector must also inspect older matching evidence: an
   // isolated replay stop must not mask a real producer failure.
   assert(integratedPick(p,merge,wf.id,inventory,load,currentId).kind==="fresh","recovered Fast history is not eligible for local validation");
  }
  readContext();
  const fingerprint=data=>JSON.stringify(integratedInventory(p,wf.id,data).map(x=>[x.id,x.run_attempt,x.status,x.conclusion,x.check_suite_id]));
  assert(fingerprint(inventory)===fingerprint(api(runsPath)),"Fast producer inventory changed");
  const live=api("actions/runs/"+prior.id);
  assert(sameRunIdentity(prior,live)&&live.run_attempt===prior.run_attempt&&live.status===prior.status&&live.conclusion===prior.conclusion,"Fast attempt changed");
  console.log("reuse="+(disposition==="reuse"));return;
 }
 throw Error("Timed out awaiting exact-SHA Fast evidence");
}

function integratedSelfTest(){
 const H="a".repeat(40),B="b".repeat(40),M="c".repeat(40),p={number:4,head:H,base:B,baseRef:"main",baseRepo:1,headRepo:1,draft:false,title:"safe"};
 const run={id:5,run_attempt:1,check_suite_id:8,workflow_id:7,path:".github/workflows/build.yml",event:"pull_request",head_sha:H,repository:{id:1},head_repository:{id:1},status:"completed",conclusion:"success"};
 const current={...run,id:10,status:"in_progress",conclusion:null};
 const job=(name,id,extra={})=>({name,id,head_sha:H,run_id:5,run_attempt:1,status:"completed",conclusion:"success",...extra});
 const anchor=(pp=p,action="synchronize",extra=[])=>job("Head validation evidence",11,{steps:[{name:"Head validation anchor",conclusion:action==="edited"?"skipped":"success"},{name:marker(pp,M,action,1),conclusion:"success"},...extra]});
 const names=["Build","Test","Inspect code","Verify plugin","Dependency Review","Dependency submission PR validation","PR Metadata Safety","Merge Gate"];
 const jobs=[anchor(),...names.map((n,i)=>job(n,20+i))];
 const pack=(key,arr)=>({[key]:arr,total_count:arr.length});
 const pick=(js=jobs,rr=run,pp=p,rs=[current,rr])=>integratedPick(pp,M,7,pack("workflow_runs",rs),x=>pack("jobs",js.map(j=>({...j,run_id:x.id}))),10);
 const mutate=(name,patch)=>jobs.map(j=>j.name===name?{...j,...patch}:j);
 const multi=(newerJobs,olderJobs=jobs,older=run,newer={...run,id:8})=>integratedPick(p,M,7,pack("workflow_runs",[current,newer,older]),x=>pack("jobs",(x.id===newer.id?newerJobs:olderJobs).map(j=>({...j,run_id:x.id}))),10);
 const other=[anchor({...p,number:9}),...jobs.slice(1)];
 const legacy=[{...anchor(),steps:[]},...jobs.slice(1)];
 const failed=mutate("Test",{conclusion:"failure"}),failedRun={...run,conclusion:"failure"};
 const replay=[{...anchor(p,"edited"),steps:[{name:"Head validation anchor",conclusion:"skipped"},{name:marker(p,M,"edited",1),conclusion:"skipped"},{name:"Metadata replay evidence admitted",conclusion:"success"}]},...jobs.slice(1)];
 const titleFailed=jobs.map(j=>j.name==="PR Metadata Safety"?{...j,conclusion:"failure",steps:[{name:"Verify canonical squash metadata policy",conclusion:"success"},{name:"Reject squash-title CI-skip directives",conclusion:"failure"}]}:j.name==="Merge Gate"?{...j,conclusion:"failure"}:j);
 const stale=[{...anchor(p,"edited"),conclusion:"failure",steps:[{name:"Head validation anchor",conclusion:"skipped"},{name:marker(p,M,"edited",1),conclusion:"skipped"},{name:"Resolve integrated metadata replay",conclusion:"success"},{name:"Reject superseded title before product validation",conclusion:"failure"},{name:"Fresh edited composition validation",conclusion:"skipped"},{name:"Metadata replay evidence admitted",conclusion:"skipped"}]},...jobs.slice(1).map(j=>j.name==="Merge Gate"?{...j,conclusion:"failure"}:j.name==="PR Metadata Safety"?j:{...j,conclusion:"skipped"})];
 const finalStale=[anchor(p,"edited",[{name:"Fresh edited composition validation",conclusion:"success"}]),...jobs.slice(1).map(j=>j.name==="Merge Gate"?{...j,conclusion:"failure",steps:[{name:"Require every authoritative component",conclusion:"success"},{name:"Recheck edited PR identity before gate completion",conclusion:"success"},{name:"Reject superseded title at gate completion",conclusion:"failure"}]}:j)];
 const livePR={number:p.number,head:{sha:H,repo:{id:p.headRepo}},base:{sha:B,ref:p.baseRef,repo:{id:p.baseRepo}},draft:false,title:p.title,state:"open",merge_commit_sha:M};
 const ev={action:"edited",pull_request:livePR},mergeCommit={sha:M,parents:[{sha:B},{sha:H}]};
 const ctx=(live,recheck=false)=>{try{integratedContext(ev,live,M,mergeCommit,p.baseRepo,recheck);return "ok"}catch(err){if(err instanceof SupersededTitle)return "stale";throw err}};
 const history=Array.from({length:20},(_,i)=>({...run,id:100+i}));
 const budgetCurrent={...current,id:200};
 const budget=(records=history,total=records.length+1,load=x=>{if(x.status!=="completed")return [];if(x.conclusion==="success")return historyJobs(x,other);throw Error("over-budget replay attempted unexpected job lookup")})=>integratedPick(p,M,7,{total_count:total,workflow_runs:[budgetCurrent,...records]},x=>pack("jobs",load(x)),200);
 const race=(select,live)=>{try{selectWithCurrentTitle(select,()=>integratedContext(ev,live,M,mergeCommit,p.baseRepo));return "ok"}catch(err){if(err instanceof SupersededTitle)return "stale";if(err instanceof ProducerSuperseded)return "superseded";throw err}};
 const superseded=stale.map(j=>j.name==="Head validation evidence"?{...j,steps:j.steps.map(x=>x.name==="Reject superseded title before product validation"?{...x,name:"Reject superseded producer before product validation"}:x)}:j);
 const finalSuperseded=replay.map(j=>j.name==="Merge Gate"?{...j,conclusion:"failure",steps:[
  {name:"Require every authoritative component",conclusion:"success"},
  {name:"Revalidate admitted producer before gate completion",conclusion:"success"},
  {name:"Recheck edited PR identity before gate completion",conclusion:"success"},
  {name:"Require revalidated replay producer",conclusion:"skipped"},
  {name:"Reject superseded title at gate completion",conclusion:"skipped"},
  {name:"Reject superseded producer at gate completion",conclusion:"failure"}]}:j);
 const historyFailure=history.map((r,i)=>i===0?{...r,conclusion:"failure"}:r);
 const historyJobs=(x,js)=>js.map(j=>({...j,run_id:x.id,run_attempt:x.run_attempt}));
 const cancelRun={...run,id:8,conclusion:"cancelled"};
 const ck={id:27,name:"Merge Gate",head_sha:H,app:{id:15368},check_suite:{id:8},status:"completed",conclusion:"success"};
 const bind=(checks,merge=[])=>integratedBind(p,pick(),pack("check_runs",checks),pack("check_runs",merge),15368);
 const replacementTitle=titleFailed.map(j=>j.name==="Head validation evidence"?{...j,steps:[...j.steps,
  {name:"Resolve replacement-HEAD product evidence",conclusion:"success"},
  {name:"Verified replacement product evidence admitted",conclusion:"success"}]}:
  names.slice(0,5).includes(j.name)?{...j,conclusion:"skipped"}:j);
 const newerReopen=jobs.map(j=>j.name==="Head validation evidence"?anchor(p,"reopened"):j);
 const historyLoad=(x,newer=other,older=failed)=>historyJobs(x,x.id===119?newer:x.id===100?older:other);
 const pendingGate={...ck,id:99,check_suite:{id:9},status:"queued",conclusion:null};
 const selfRun={...current,check_suite_id:9};
 const historicalRun={...run,id:3,check_suite_id:12,conclusion:"failure"};
 const olderGate={...ck,id:89,check_suite:{id:12},conclusion:"failure"};
 const selfJob=job("Merge Gate",99,{run_id:selfRun.id,status:"queued",conclusion:null});
 const oldJob=job("Merge Gate",89,{run_id:historicalRun.id,conclusion:"failure",completed_at:"2026-01-01T00:00:00Z"});
 const gateDecision={...pick(),gate:{...pick().gate,started_at:"2026-01-01T00:01:00Z"}};
 const bindInventory=(checks,mergeChecks=[],records=[selfRun,historicalRun],load=r=>pack("jobs",r.id===selfRun.id?[selfJob]:[oldJob]),attempt=1)=>integratedBind(p,gateDecision,pack("check_runs",checks),pack("check_runs",mergeChecks),15368,records,load,10,attempt,M);
 const rerun={...run,run_attempt:2};
 const rerunGate={...gateDecision.gate,run_attempt:2};
 const priorCheck={...ck,id:26,conclusion:"failure"};
 const priorJob={...oldJob,id:26,run_id:run.id,run_attempt:1};
 const priorRun={...run,conclusion:"failure"};
 const historicalBind=(historical={run:priorRun,job:priorJob},check=priorCheck)=>integratedBind(p,{kind:"reuse",run:rerun,gate:rerunGate},pack("check_runs",[ck,check]),pack("check_runs",[]),15368,[rerun],()=>pack("jobs",[rerunGate]),10,1,M,()=>historical);
 const inventory=(...rs)=>pack("workflow_runs",rs);
 const finalInventory=(after,live=livePR)=>race(()=>verifyFinalInventory(inventory(current,run),after,p,7,10,()=>integratedContext(ev,live,M,mergeCommit,p.baseRepo)),live);
 const advance=(live,js=[],context=()=>p)=>{try{verifyAttemptAdvance(run,live,()=>pack("jobs",js),context);return "unexpected"}catch(e){if(e instanceof ProducerSuperseded)return "superseded";throw e}};
 const foreignGate={...oldJob,run_id:6,completed_at:"2026-01-01T00:02:00Z"};
 const foreignRun={...historicalRun,id:6,pull_requests:[{number:9,head:{sha:H,repo:{id:1}},base:{sha:B,ref:"main",repo:{id:1}}}]};
 const foreignBind=(a=anchor({...p,number:9}),r=foreignRun)=>bindInventory([ck,olderGate],[],[selfRun,r],()=>pack("jobs",[foreignGate,{...a,run_id:r.id}]));
 const stopRun={...historicalRun,pull_requests:[{number:p.number,head:{sha:H,repo:{id:1}},base:{sha:B,ref:"main",repo:{id:1}}}]};
 const stopJobs=historyJobs(stopRun,superseded).map(j=>j.name==="Merge Gate"?{...oldJob,steps:[{name:"Require every authoritative component",conclusion:"failure"}]}:j.name==="Head validation evidence"?{...j,steps:[...j.steps,{name:"Reject superseded title before product validation",conclusion:"skipped"}]}:j);
 const stopBind=(js=stopJobs,rr=stopRun)=>bindInventory([ck,olderGate],[],[selfRun,rr],()=>pack("jobs",js));
 const cases=[
  ["verified older pre-product supersession does not force fresh again",()=>stopBind(),"reuse"],
  ["pre-product stop with actual product failure forces fresh",()=>stopBind(stopJobs.map(j=>j.name==="Test"?{...j,conclusion:"failure"}:j)),"fresh"],
  ["pre-product stop with executed product success forces fresh",()=>stopBind(stopJobs.map(j=>j.name==="Test"?{...j,conclusion:"success"}:j)),"fresh"],
  ["pre-product stop with absent provider association forces fresh",()=>stopBind(stopJobs,{...stopRun,pull_requests:[]}),"fresh"],
  ["pre-product stop with different composition forces fresh",()=>stopBind(stopJobs,{...stopRun,pull_requests:[{...stopRun.pull_requests[0],number:9}]}),"fresh"],
  ["pre-product stop with wrong gate failure step forces fresh",()=>stopBind(stopJobs.map(j=>j.name==="Merge Gate"?{...j,steps:[]}:j)),"fresh"],
  ["pre-product stop with missing product component blocks",()=>stopBind(stopJobs.filter(j=>j.name!=="Test")),"reject"],
  ["pre-product stop with late completion blocks",()=>stopBind(stopJobs.map(j=>j.name==="Merge Gate"?{...j,completed_at:"2026-01-01T00:02:00Z"}:j)),"reject"],
  ["pre-product stop with failed metadata forces fresh",()=>stopBind(stopJobs.map(j=>j.name==="PR Metadata Safety"?{...j,conclusion:"failure"}:j)),"fresh"],
  ["pre-product stop with unverified resolver forces fresh",()=>stopBind(stopJobs.map(j=>j.name==="Head validation evidence"?{...j,steps:j.steps.map(s=>s.name==="Resolve integrated metadata replay"?{...s,conclusion:"failure"}:s)}:j)),"fresh"],
  ["newer verified foreign terminal gate forces fresh",()=>foreignBind(),"fresh"],
  ["newer matching terminal gate remains blocked",()=>foreignBind(anchor()),"reject"],
  ["foreign gate missing PR association blocked",()=>foreignBind(anchor({...p,number:9}),{...foreignRun,pull_requests:[]}),"reject"],
  ["foreign gate ambiguous association blocked",()=>foreignBind(anchor({...p,number:9}),{...foreignRun,pull_requests:[...foreignRun.pull_requests,...foreignRun.pull_requests]}),"reject"],
  ["foreign gate mismatched association blocked",()=>foreignBind(anchor({...p,number:9}),{...foreignRun,pull_requests:[{...foreignRun.pull_requests[0],number:4}]}),"reject"],
  ["unexecuted foreign marker remains blocked",()=>foreignBind(anchor({...p,number:9},"edited")),"reject"],
  ["producer advance pending typed",()=>advance({...run,run_attempt:2,status:"queued",conclusion:null}),"superseded"],
  ["producer advance completed success typed",()=>advance({...run,run_attempt:2},historyJobs({...run,run_attempt:2},jobs)),"superseded"],
  ["producer advance failed blocked",()=>advance({...run,run_attempt:2,conclusion:"failure"}),"reject"],
  ["producer advance pending failed job blocked",()=>advance({...run,run_attempt:2,status:"in_progress",conclusion:null},[job("Test",90,{run_attempt:2,conclusion:"failure"})]),"reject"],
  ["producer advance wrong workflow blocked",()=>advance({...run,run_attempt:2,workflow_id:99}),"reject"],
  ["producer advance unchanged blocked",()=>advance(run),"reject"],
  ["producer advance context drift blocked",()=>advance({...run,run_attempt:2,status:"queued",conclusion:null},[],()=>{throw Error("context drift")}),"reject"],
  ["admitted old successful attempt verified before typed advance",()=>race(()=>verifyAdmittedAdvance(p,M,7,10,current,{...run,run_attempt:2,status:"queued",conclusion:null},1,()=>run,r=>pack("jobs",r.run_attempt===1?jobs:[]),()=>p),livePR),"superseded"],
  ["admitted old failed attempt cannot recover",()=>race(()=>verifyAdmittedAdvance(p,M,7,10,current,{...run,run_attempt:2,status:"queued",conclusion:null},1,()=>failedRun,r=>pack("jobs",failed),()=>p),livePR),"reject"],
  ["admitted old foreign composition cannot recover",()=>race(()=>verifyAdmittedAdvance(p,M,7,10,current,{...run,run_attempt:2,status:"queued",conclusion:null},1,()=>run,r=>pack("jobs",other),()=>p),livePR),"reject"],
  ["selected attempt advance during final inventory typed",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,{...run,run_attempt:2,status:"queued",conclusion:null}),p,7,10,()=>p,run,()=>pack("jobs",[])),livePR),"superseded"],
  ["different run advance during final inventory blocked",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory({...current,run_attempt:2},run),p,7,10,()=>p,run,()=>pack("jobs",[])),livePR),"reject"],
  ["ready source Fast proof exact draft",()=>readyFastDecision(p,M,run,[anchor({...p,draft:true}),...jobs.slice(1)],"Build"),"reuse"],
  ["ready replay supersession selects local checks",()=>readyFastDecision(p,M,failedRun,finalSuperseded,"Test"),"recovered"],
  ["ready early supersession selects local checks",()=>readyFastDecision(p,M,failedRun,superseded,"Build"),"recovered"],
  ["ready product failure not recovered",()=>readyFastDecision(p,M,failedRun,failed,"Build"),"reject"],
  ["ready failed replay with failed component blocked",()=>readyFastDecision(p,M,failedRun,finalSuperseded.map(j=>j.name==="Test"?{...j,conclusion:"failure"}:j),"Test"),"reject"],
  ["ready foreign failed replay blocked",()=>readyFastDecision({...p,number:9},M,failedRun,finalSuperseded,"Test"),"reject"],
  ["ready successful replay cannot be reused",()=>readyFastDecision(p,M,run,replay,"Test"),"fresh"],
  ["ready prior ready run cannot be reused transitively",()=>readyFastDecision(p,M,run,[anchor(p,"ready_for_review"),...jobs.slice(1)],"Build"),"fresh"],
  ["poll cadence preserves one-hour horizon within normal budget",()=>{assert(replayBudget.maxPolls*replayBudget.pollSeconds===3600,"wait horizon changed");assert(3*replayBudget.maxPolls+3+gateLimits.maxCompetitors<=replayBudget.maxRequests-terminalReserve,"normal poll budget too small");return "ok"},"ok"],
  ["terminal reserve covers maximum check and competitor reads",()=>{const api=budgetedApi(()=>true,495);for(let i=0;i<395-terminalReserve;i++)api("poll");api.finalize();for(let i=0;i<terminalReserve;i++)api("terminal");return "ok"},"ok"],
  ["same-run prior terminal failure forces fresh",()=>historicalBind(),"fresh"],
  ["prior attempt late failure blocked",()=>historicalBind({run:priorRun,job:{...priorJob,completed_at:"2026-01-01T00:02:00Z"}}),"reject"],
  ["prior attempt wrong suite blocked",()=>historicalBind({run:{...priorRun,check_suite_id:999},job:priorJob}),"reject"],
  ["prior attempt pending blocked",()=>historicalBind({run:{...priorRun,status:"in_progress"},job:priorJob}),"reject"],
  ["prior attempt job identity mismatch blocked",()=>historicalBind({run:priorRun,job:{...priorJob,run_attempt:2}}),"reject"],
  ["prior attempt wrong workflow blocked",()=>historicalBind({run:{...priorRun,workflow_id:99},job:priorJob}),"reject"],
  ["historical check lookup cached only by exact identity",()=>{let n=0;const load=historicalGateLoader(path=>{n++;return path==="actions/jobs/26"?priorJob:priorRun});load(rerun,priorCheck);load(rerun,priorCheck);assert(n===2,"historical cache");return "ok"},"ok"],
  ["final inventory unchanged",()=>finalInventory(inventory(current,run)),"ok"],
  ["final inventory verified newer foreign composition is not supersession",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,run,{...foreignRun,id:11}),p,7,10,()=>p,run,r=>pack("jobs",historyJobs(r,other)),M),livePR),"ok"],
  ["final inventory foreign association without executed marker remains blocked",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,run,{...foreignRun,id:11}),p,7,10,()=>p,run,r=>pack("jobs",historyJobs(r,replay)),M),livePR),"superseded"],
  ["final inventory matching newer producer remains blocked",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,run,{...foreignRun,id:11}),p,7,10,()=>p,run,r=>pack("jobs",historyJobs(r,jobs)),M),livePR),"superseded"],
  ["final inventory ambiguous foreign association remains blocked",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,run,{...foreignRun,id:11,pull_requests:[]}),p,7,10,()=>p,run,r=>pack("jobs",historyJobs(r,other)),M),livePR),"superseded"],
  ["final inventory mixed foreign attempt remains blocked",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,run,{...foreignRun,id:11}),p,7,10,()=>p,run,r=>pack("jobs",other),M),livePR),"reject"],
  ["final inventory foreign proof plus unknown newer run remains blocked",()=>race(()=>verifyFinalInventory(inventory(current,run),inventory(current,run,{...foreignRun,id:11},{...current,id:12}),p,7,10,()=>p,run,r=>pack("jobs",r.id===11?historyJobs(r,other):[]),M),livePR),"superseded"],
  ["final inventory new canonical run typed",()=>finalInventory(inventory(current,run,{...current,id:11})),"superseded"],
  ["final inventory new run and title drift typed",()=>finalInventory(inventory(current,run,{...current,id:11}),{...livePR,title:"new title"}),"stale"],
  ["final inventory existing attempt changed blocks",()=>finalInventory(inventory(current,{...run,run_attempt:2},{...current,id:11})),"reject"],
  ["final inventory missing existing run blocks",()=>finalInventory(inventory(current,{...current,id:11})),"reject"],
  ["final inventory older addition blocks",()=>finalInventory(inventory(current,run,{...run,id:3})),"reject"],
  ["final inventory unknown newer status blocks",()=>finalInventory(inventory(current,run,{...current,id:11,status:"unknown"})),"reject"],
  ["final inventory incoherent newer conclusion blocks",()=>finalInventory(inventory(current,run,{...current,id:11,conclusion:"failure"})),"reject"],
  ["final inventory composition drift blocks",()=>finalInventory(inventory(current,run,{...current,id:11}),{...livePR,base:{...livePR.base,ref:"other"}}),"reject"],
  ["Unicode NBSP ref accepted",()=>integratedMarker(run,marker({...p,baseRef:"release\u00a0candidate"},M,"reopened",1)),"reopened"],
  ["Unicode ref exact composition reused",()=>{const pp={...p,baseRef:"release\u00a0candidate"};return pick([anchor(pp),...jobs.slice(1)],run,pp).kind},"reuse"],
  ["ASCII whitespace ref rejected",()=>integratedMarker(run,marker({...p,baseRef:"release candidate"},M,"reopened",1)),"reject"],
  ["ASCII control ref rejected",()=>integratedMarker(run,marker({...p,baseRef:"release\tcandidate"},M,"reopened",1)),"reject"],
  ["late producer supersession marker recovers fresh",()=>multi(finalSuperseded.map(j=>j.name==="Merge Gate"?{...j,steps:j.steps.map(st=>st.name==="Require revalidated replay producer"?{...st,conclusion:"success"}:st)}:j),jobs,run,{...run,id:8,conclusion:"failure"}).kind,"fresh"],
  ["canonical success",()=>pick().kind,"reuse"],
  ["complete over-budget green history uses fresh proof",()=>budget().kind,"fresh"],
  ["over-budget failed history remains blocked",()=>budget(history.map((r,i)=>i===0?{...r,conclusion:"failure"}:r)).kind,"reject"],
  ["over-budget pending history waits",()=>budget(history.map((r,i)=>i===0?{...r,status:"in_progress",conclusion:null}:r)).kind,"wait"],
  ["over-budget newer exact reopen permits fresh only",()=>budget(historyFailure,21,x=>historyLoad(x,newerReopen)).kind,"fresh"],
  ["over-budget newer foreign green cannot mask failure",()=>budget(historyFailure,21,x=>historyLoad(x,other)).kind,"reject"],
  ["over-budget newer legacy green cannot mask failure",()=>budget(historyFailure,21,x=>historyLoad(x,legacy)).kind,"reject"],
  ["over-budget newer replay cannot mask failure",()=>budget(historyFailure,21,x=>historyLoad(x,replay)).kind,"reject"],
  ["over-budget newer matching failure blocks older green",()=>budget(history.map((r,i)=>i===19?{...r,conclusion:"failure"}:r),21,x=>historyJobs(x,x.id===119?failed:newerReopen)).kind,"reject"],
  ["over-budget unknown record within prefix blocks recovery",()=>budget(historyFailure,21,x=>historyJobs(x,x.id===119?[]:newerReopen)).kind,"reject"],
  ["over-budget disposition bound blocks unchecked history",()=>budget([...history.map(r=>({...r,conclusion:"failure"})),{...run,id:99,conclusion:"failure"}],22,x=>historyJobs(x,other)).kind,"reject"],
  ["over-budget newer green not silently excluded",()=>budget([...history,{...run,id:201}],22,x=>historyJobs(x,newerReopen)).kind,"reject"],
  ["over-budget unrelated failure selects fresh",()=>budget(historyFailure,21,x=>historyJobs(x,other)).kind,"fresh"],
  ["over-budget matching failure blocked",()=>budget(historyFailure,21,x=>historyJobs(x,x.id===100?failed:other)).kind,"reject"],
  ["over-budget matching pre-product supersession selects fresh",()=>budget(historyFailure,21,x=>historyJobs(x,x.id===100?superseded:other)).kind,"fresh"],
  ["over-budget non-success scan bounded",()=>budget(Array.from({length:21},(_,i)=>({...run,id:100+i,conclusion:"failure"})),22,()=>[]).kind,"reject"],
  ["over-budget cancellation with no jobs selects fresh",()=>budget(history.map((r,i)=>i===0?{...r,conclusion:"cancelled"}:r),21,x=>x.id===100?[]:historyJobs(x,other)).kind,"fresh"],
  ["cancelled initial zero-job run cannot supply proof",()=>multi([],jobs,run,cancelRun).kind,"fresh"],
  ["cancelled zero-job rerun blocked",()=>multi([],jobs,run,{...cancelRun,run_attempt:2}).kind,"reject"],
  ["cancelled executed run blocked",()=>multi(jobs,jobs,run,cancelRun).kind,"reject"],
  ["zero-job failure blocked",()=>multi([],jobs,run,{...cancelRun,conclusion:"failure"}).kind,"reject"],
  ["zero-job cancellation cannot mask failed producer",()=>multi([],failed,failedRun,cancelRun).kind,"reject"],
  ["same-title pre-product supersession recovers fresh",()=>multi(superseded,jobs,run,{...run,id:8,conclusion:"failure"}).kind,"fresh"],
  ["same-title supersession cannot mask title failure",()=>multi(superseded.map(j=>j.name==="PR Metadata Safety"?{...j,conclusion:"failure"}:j),jobs,run,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["same-title supersession cannot mask product failure",()=>multi(superseded.map(j=>j.name==="Test"?{...j,conclusion:"failure"}:j),jobs,run,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["same-title supersession cannot mask older failed producer",()=>multi(superseded,failed,failedRun,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["same-title gate supersession recovers fresh",()=>multi(finalSuperseded,jobs,run,{...run,id:8,conclusion:"failure"}).kind,"fresh"],
  ["same-title gate supersession without aggregate proof rejected",()=>multi(finalSuperseded.map(j=>j.name==="Merge Gate"?{...j,steps:j.steps.map(x=>x.name==="Require every authoritative component"?{...x,conclusion:"failure"}:x)}:j),jobs,run,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["budget preserves terminal reserve",()=>{const api=budgetedApi(()=>true,replayBudget.sharedHeadroom+replayBudget.terminalReserve+2);api("one");api("two");let blocked=false;try{api("three")}catch{blocked=true}assert(blocked,"reserve consumed");api.finalize();api("final");return "ok"},"ok"],
  ["budget rejects depleted shared quota",()=>budgetedApi(()=>true,100)("x"),"reject"],
  ["budget absolute invocation cap",()=>{const api=budgetedApi(()=>true,5000);api.finalize();for(let i=0;i<replayBudget.maxRequests;i++)api("x");return api("overflow")},"reject"],
  ["completed attempt job cache keyed by attempt and terminal result",()=>{let count=0;const load=attemptLoader(()=>{count++;return pack("jobs",[])});load(run);load(run);load({...run,run_attempt:2});load({...run,conclusion:"failure"});assert(count===3,"wrong terminal cache");return "ok"},"ok"],
  ["pending jobs never cached",()=>{let count=0;const load=attemptLoader(()=>{count++;return pack("jobs",[])});load(current);load(current);assert(count===2,"pending cache");return "ok"},"ok"],
  ["terminal mixed attempt not cached",()=>attemptLoader(()=>pack("jobs",[job("Test",99,{run_attempt:2})]))(run),"reject"],
  ["over-budget truncated response rejected",()=>budget(history,22).kind,"reject"],
  ["over-budget duplicate identity rejected",()=>budget([...history.slice(0,-1),history[0]]).kind,"reject"],
  ["over-budget invalid run identity rejected",()=>budget(history.map((r,i)=>i===0?{...r,run_attempt:0}:r)).kind,"reject"],
  ["newer queued supersession with title drift",()=>race(()=>pick(jobs,run,p,[current,{...run,id:11,status:"queued",conclusion:null}]),{...livePR,title:"new"}),"stale"],
  ["newer matching supersession with title drift",()=>race(()=>pick(jobs,run,p,[current,{...run,id:11}]),{...livePR,title:"new"}),"stale"],
  ["newer matching without title drift remains blocked",()=>race(()=>pick(jobs,run,p,[current,{...run,id:11}]),livePR),"superseded"],
  ["newer matching with retarget remains blocked",()=>race(()=>pick(jobs,run,p,[current,{...run,id:11}]),{...livePR,title:"new",base:{...livePR.base,ref:"other"}}),"reject"],
  ["unrelated API failure not title recovery",()=>race(()=>{throw Error("API failure")},{...livePR,title:"new"}),"reject"],
  ["no older producer",()=>pick(jobs,run,p,[current]).kind,"fresh"],
  ["changed base",()=>pick(jobs,run,{...p,base:"d".repeat(40)}).kind,"fresh"],
  ["different PR",()=>pick(jobs,run,{...p,number:9}).kind,"fresh"],
  ["different PR cannot mask exact failure",()=>multi(other,failed,failedRun).kind,"reject"],
  ["different PR cannot mask exact success",()=>multi(other).kind,"reuse"],
  ["other base cannot mask exact failure",()=>multi([anchor({...p,base:"d".repeat(40)}),...jobs.slice(1)],failed,failedRun).kind,"reject"],
  ["legacy green cannot mask exact failure",()=>multi(legacy,failed,failedRun).kind,"reject"],
  ["malformed marker cannot select fresh",()=>pick([{...anchor(),steps:[{name:"Head validation anchor",conclusion:"success"},{name:"Product identity PR-bad",conclusion:"success"}]},...jobs.slice(1)]).kind,"reject"],
  ["marker wrong attempt rejected",()=>pick([{...anchor(),steps:anchor().steps.map(x=>({...x,name:x.name.replace("ATTEMPT-1","ATTEMPT-2")}))},...jobs.slice(1)]).kind,"reject"],
  ["replay cannot mask exact product failure",()=>multi(replay,failed,failedRun).kind,"reject"],
  ["failed replay component cannot be ignored",()=>multi(replay.map(x=>x.name==="Dependency submission PR validation"?{...x,conclusion:"failure"}:x)).kind,"reject"],
  ["draft producer",()=>pick([anchor({...p,draft:true}),...jobs.slice(1)]).kind,"fresh"],
  ["pending anchor",()=>pick(mutate("Head validation evidence",{status:"in_progress"}),{...run,status:"in_progress",conclusion:null}).kind,"wait"],
  ["queued producer without jobs",()=>pick([],{...run,status:"queued",conclusion:null}).kind,"wait"],
  ["terminal run with pending anchor",()=>pick(mutate("Head validation evidence",{status:"in_progress"})).kind,"reject"],
  ["unknown pending state",()=>pick(jobs,{...run,status:"unknown",conclusion:null}).kind,"reject"],
  ["pending canonical",()=>pick(jobs,{...run,status:"in_progress",conclusion:null}).kind,"wait"],
  ["terminal matching failure",()=>pick(mutate("Test",{conclusion:"failure"}),{...run,conclusion:"failure"}).kind,"reject"],
  ["cancelled producer",()=>pick(jobs,{...run,conclusion:"cancelled"}).kind,"reject"],
  ["neutral component",()=>pick(mutate("Test",{conclusion:"neutral"})).kind,"reject"],
  ["skipped replacement fallback",()=>pick(mutate("Test",{conclusion:"skipped"})).kind,"fresh"],
  ["ready producer fallback",()=>pick([anchor(p,"ready_for_review"),...jobs.slice(1)]).kind,"fresh"],
  ["edited canonical needs marker",()=>pick([anchor(p,"edited"),...jobs.slice(1)]).kind,"reject"],
  ["edited fresh producer",()=>pick([anchor(p,"edited",[{name:"Fresh edited composition validation",conclusion:"success"}]),...jobs.slice(1)]).kind,"reuse"],
  ["fresh edit cannot supply generic Fast anchor",()=>stepConclusion(anchor(p,"edited"),"Head validation anchor"),"skipped"],
  ["explicit replay excluded",()=>pick([{...anchor(p,"edited"),steps:[{name:"Head validation anchor",conclusion:"skipped"},{name:marker(p,M,"edited",1),conclusion:"skipped"},{name:"Metadata replay evidence admitted",conclusion:"success"}]},...jobs.slice(1)]).kind,"fresh"],
  ["title-only failure fresh",()=>pick(titleFailed,failedRun).kind,"fresh"],
  ["verified replacement title-only recovery",()=>pick(replacementTitle,failedRun).kind,"fresh"],
  ["replacement resolver success without admission is not proof",()=>pick(replacementTitle.map(j=>j.name==="Head validation evidence"?{...j,steps:j.steps.filter(x=>x.name!=="Verified replacement product evidence admitted")}:j),failedRun).kind,"reject"],
  ["replacement proof failure cannot recover",()=>pick(replacementTitle.map(j=>j.name==="Head validation evidence"?{...j,steps:j.steps.map(x=>x.name==="Resolve replacement-HEAD product evidence"?{...x,conclusion:"failure"}:x)}:j),failedRun).kind,"reject"],
  ["replacement actual product failure blocked",()=>pick(replacementTitle.map(j=>j.name==="Build"?{...j,conclusion:"failure"}:j),failedRun).kind,"reject"],
  ["replacement submission skip blocked",()=>pick(replacementTitle.map(j=>j.name==="Dependency submission PR validation"?{...j,conclusion:"skipped"}:j),failedRun).kind,"reject"],
  ["replacement specialized failure blocked",()=>pick([...replacementTitle,job("Native Runtime Evidence / gate",80,{conclusion:"failure"})],failedRun).kind,"reject"],
  ["replacement marker on reopen not admitted",()=>pick(replacementTitle.map(j=>j.name==="Head validation evidence"?{...j,steps:j.steps.map(x=>x.name.startsWith("Product identity PR-")?{...x,name:marker(p,M,"reopened",1)}:x)}:j),failedRun).kind,"reject"],
  ["metadata infrastructure failure blocked",()=>pick(jobs.map(j=>["PR Metadata Safety","Merge Gate"].includes(j.name)?{...j,conclusion:"failure"}:j),failedRun).kind,"reject"],
  ["newer unrelated composition ignored",()=>multi(other,jobs,run,{...run,id:11}).kind,"reuse"],
  ["newer unrelated cannot mask failure",()=>multi(other,failed,failedRun,{...run,id:11}).kind,"reject"],
  ["stale pre-product forces fresh",()=>multi(stale,jobs,run,{...run,id:8,conclusion:"failure"}).kind,"fresh"],
  ["stale pre-product cannot mask failed producer",()=>multi(stale,failed,failedRun,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["stale pre-product actual product failure blocked",()=>multi(stale.map(j=>j.name==="Test"?{...j,conclusion:"failure"}:j),jobs,run,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["stale pre-product without explicit verdict blocked",()=>multi(stale.map(j=>j.name==="Head validation evidence"?{...j,steps:j.steps.filter(x=>x.name!=="Reject superseded title before product validation")}:j),jobs,run,{...run,id:8,conclusion:"failure"}).kind,"reject"],
  ["final title-only failure fresh",()=>pick(finalStale,failedRun).kind,"fresh"],
  ["final identity API failure blocked",()=>pick(finalStale.map(j=>j.name==="Merge Gate"?{...j,steps:j.steps.map(x=>x.name==="Recheck edited PR identity before gate completion"?{...x,conclusion:"failure"}:x)}:j),failedRun).kind,"reject"],
  ["final aggregate failure blocked",()=>pick(finalStale.map(j=>j.name==="Merge Gate"?{...j,steps:j.steps.map(x=>x.name==="Require every authoritative component"?{...x,conclusion:"failure"}:x)}:j),failedRun).kind,"reject"],
  ["pending replay waits",()=>pick(replay,{...run,status:"in_progress",conclusion:null}).kind,"wait"],
  ["failed aggregate replay blocked",()=>pick(replay.map(j=>j.name==="Merge Gate"?{...j,conclusion:"failure"}:j),failedRun).kind,"reject"],
  ["completion same attempt",()=>{verifyReplayDecision(pick(),5,1);return "ok"},"ok"],
  ["title superseded during resolver wait",()=>ctx({...livePR,title:"new title"}),"stale"],
  ["title plus retarget not classified stale",()=>ctx({...livePR,title:"new title",base:{...livePR.base,ref:"other"}}),"reject"],
  ["invalid title not classified stale",()=>ctx({...livePR,title:null}),"reject"],
  ["gate recheck classifies verified title supersession",()=>ctx({...livePR,title:"new title"},true),"stale"],
  ["gate recheck rejects composition drift",()=>ctx({...livePR,title:"new title",merge_commit_sha:H},true),"reject"],
  ["neutral plus skipped not fresh",()=>pick(jobs.map(j=>j.name==="Test"?{...j,conclusion:"neutral"}:j.name==="Build"?{...j,conclusion:"skipped"}:j)).kind,"reject"],
  ["completion superseded attempt",()=>{verifyReplayDecision(pick(),5,2);return "ok"},"reject"],
  ["completion different producer",()=>{verifyReplayDecision(pick(),6,1);return "ok"},"reject"],
  ["completion no reusable proof",()=>{verifyReplayDecision({kind:"fresh"},5,1);return "ok"},"reject"],
  ["title plus product failure",()=>pick(jobs.map(j=>["PR Metadata Safety","Merge Gate","Test"].includes(j.name)?{...j,conclusion:"failure"}:j),{...run,conclusion:"failure"}).kind,"reject"],
  ["wrong attempt",()=>pick(mutate("Test",{run_attempt:2})).kind,"reject"],
  ["missing required component",()=>pick(jobs.filter(j=>j.name!=="Test")).kind,"reject"],
  ["newer event",()=>pick(jobs,run,p,[current,{...run,id:11}]).kind,"reject"],
  ["bound exact gate",()=>{bind([ck]);return "ok"},"ok"],
  ["foreign publisher",()=>{bind([ck,{...ck,id:40,app:{id:99}}]);return "ok"},"reject"],
  ["missing gate",()=>{bind([]);return "ok"},"reject"],
  ["wrong suite",()=>{bind([{...ck,check_suite:{id:9}}]);return "ok"},"reject"],
  ["duplicate gate",()=>{bind([ck],[ck]);return "ok"},"reject"],
  ["failed gate",()=>{bind([{...ck,conclusion:"failure"}]);return "ok"},"reject"],
  ["unbound pending competitor blocked",()=>{bind([ck,pendingGate]);return "ok"},"reject"],
  ["bound exact current pending gate excluded",()=>bindInventory([ck,pendingGate]),"reuse"],
  ["current attempt mismatch rejected",()=>bindInventory([ck,pendingGate],[],[selfRun,historicalRun],undefined,2),"reject"],
  ["wrong current check job id rejected",()=>bindInventory([ck,{...pendingGate,id:98}]),"reject"],
  ["same-app unknown failed check rejected",()=>bind([ck,olderGate]),"reject"],
  ["same-app unknown failed merge check rejected",()=>bind([ck],[{...olderGate,head_sha:M}]),"reject"],
  ["verified older terminal competing failure forces fresh",()=>bindInventory([ck,olderGate]),"fresh"],
  ["older neutral competitor forces fresh",()=>bindInventory([ck,{...olderGate,conclusion:"neutral"}],[],[selfRun,historicalRun],()=>pack("jobs",[{...oldJob,conclusion:"neutral"}])),"fresh"],
  ["older cancelled competitor forces fresh",()=>bindInventory([ck,{...olderGate,conclusion:"cancelled"}],[],[selfRun,{...historicalRun,conclusion:"cancelled"}],()=>pack("jobs",[{...oldJob,conclusion:"cancelled"}])),"fresh"],
  ["older gate on merge verified independently",()=>bindInventory([ck],[{...olderGate,head_sha:M}],[selfRun,historicalRun],()=>pack("jobs",[{...oldJob,head_sha:M}])),"fresh"],
  ["older gate after selected proof began blocked",()=>bindInventory([ck,olderGate],[],[selfRun,historicalRun],()=>pack("jobs",[{...oldJob,completed_at:"2026-01-01T00:02:00Z"}])),"reject"],
  ["newer competing failure blocked",()=>bindInventory([ck,olderGate],[],[selfRun,{...historicalRun,id:6}],()=>pack("jobs",[{...oldJob,run_id:6}])),"reject"],
  ["unrelated pending competitor blocked",()=>bindInventory([ck,pendingGate],[],[{...selfRun,id:11}],()=>pack("jobs",[{...selfJob,run_id:11}])),"reject"],
  ["competing gate stale attempt blocked",()=>bindInventory([ck,olderGate],[],[selfRun,{...historicalRun,run_attempt:2}]),"reject"],
  ["duplicate competing check identity blocked",()=>bindInventory([ck,olderGate],[olderGate]),"reject"],
  ["historical successful competitor remains non-authoritative",()=>bindInventory([ck,{...olderGate,conclusion:"success"}]),"reuse"]
 ];
 for(const [name,fn,want] of cases){let got;try{got=fn()}catch{got="reject"}assert(got===want,"integrated fixture "+name+" got "+got+" expected "+want)}
 return cases.length;
}

function main() {
 if(process.argv[2]==="--ready-fast"&&process.argv.length===4){readyFastMain(process.argv[3]);return;}
 if (process.argv.slice(2).join(" ") === "--integrated-self-test") {
  console.log("Integrated metadata replay fixtures: "+integratedSelfTest()+" PASS");return;
 }
 if(["--integrated-replay","--integrated-recheck","--integrated-final-attempt"].includes(process.argv[2])&&process.argv.length===4){
  const finalOnly=process.argv[2]==="--integrated-final-attempt",recheck=process.argv[2]!=="--integrated-replay";
  try{integratedMain(process.argv[3],recheck,finalOnly)}catch(err){
   if(err instanceof SupersededTitle){console.log("title_stale=true");return}
   // A typed producer stop has already re-read exact live identity and title
   // via selectWithCurrentTitle. The workflow records a failed non-product
   // disposition, never a green Merge Gate or proof of the newer event.
   if(err instanceof ProducerSuperseded){console.log("producer_superseded=true");return}
   throw err;
  }
  return;
 }
 if (process.argv.slice(2).join(" ") === "--self-test") {
  console.log("Metadata authority fixtures: " + (selfTest() + paginationSelfTest()) + " PASS");
  return;
 }
 assert(process.argv.length === 2, "unexpected arguments");
 const event = JSON.parse(fs.readFileSync(process.env.GITHUB_EVENT_PATH, "utf8"));
 const repository = process.env.GITHUB_REPOSITORY;
 const merge = process.env.GITHUB_SHA;
 assert(typeof repository === "string" && /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repository), "invalid repository");
 assert(sha(merge) && Number.isSafeInteger(event.pull_request?.number), "invalid event");
 function api(suffix) {
  return JSON.parse(execFileSync("gh", ["api", "repos/" + repository + "/" + suffix], {encoding:"utf8",maxBuffer:16*1024*1024}));
 }
 const live = api("pulls/" + event.pull_request.number);
 const p = context(event, live, merge, api("git/commits/" + merge), event.repository?.id);
 const policy = JSON.parse(fs.readFileSync(".github/merge-gate-policy.json","utf8"));
 assert(policy.repository_settings?.squash_merge_commit_title === "PR_TITLE" && policy.repository_settings?.squash_merge_commit_message === "BLANK", "squash metadata policy mismatch");
 assert(Number.isSafeInteger(policy.actions_integration_id) && policy.actions_integration_id>0,"invalid Actions integration identity");
 execFileSync("python3", [".github/scripts/check-squash-message-safety.py"], {stdio:"inherit",env:{...process.env,GH_TOKEN:"",PR_TITLE:p.title}});
 function recheckContext() {
  context(event,api("pulls/"+p.number),merge,api("git/commits/"+merge),event.repository?.id);
 }
 if (event.action !== "edited") {
  recheckContext();
  console.log("METADATA_VALID_CURRENT_SOURCE_EVENT; product proof remains independently required.");
  return;
 }
 // Staging deliberately refuses self-modified producer and metadata authority.
 for (const path of [".github/workflows/build.yml",".github/merge-gate-policy.json",".github/workflows/java-lts.yml",".github/workflows/native-runtime-evidence.yml",".github/workflows/starter-driver-e2e.yml"]) {
  trustedBlob(api("contents/"+path+"?ref="+p.base),api("contents/"+path+"?ref="+merge));
 }
 for (const path of [".github/workflows/pr-metadata-authority.yml",".github/scripts/pr-metadata-authority.cjs",".github/scripts/check-squash-message-safety.py"]) {
  trustedBlob(api("contents/"+path+"?ref="+p.base),api("contents/"+path+"?ref="+p.head));
 }
 const workflow = api("actions/workflows/build.yml");
 assert(workflow.path === ".github/workflows/build.yml", "canonical workflow path mismatch");
 const runsPath = "actions/runs?event=pull_request&head_sha="+p.head+"&per_page=100";
 const inventory = api(runsPath);
 const {run,jobs} = chooseRun(p,merge,workflow.id,inventory,r=>api("actions/runs/"+r.id+"/attempts/"+r.run_attempt+"/jobs?per_page=100"));
 const headChecks = readGateChecks(api,p.head), mergeChecks = readGateChecks(api,merge);
 const result = validateGate(p,run,jobs,headChecks,mergeChecks,policy.actions_integration_id);
 // Bounded consistency read, not polling. Reject run inventory/attempt/gate changes.
 const fingerprint = list => JSON.stringify(candidates(p,workflow.id,list).map(x=>[x.id,x.run_attempt,x.status,x.conclusion,x.check_suite_id]));
 recheckContext();
 assert(fingerprint(inventory)===fingerprint(api(runsPath)),"producer inventory changed during observation");
 const current = api("actions/runs/"+run.id);
 assert(current.run_attempt===run.run_attempt && current.status===run.status && current.conclusion===run.conclusion,"producer changed during observation");
 const finalHeadChecks = readGateChecks(api,p.head), finalMergeChecks = readGateChecks(api,merge);
 assert(checkFingerprint(headChecks)===checkFingerprint(finalHeadChecks)&&checkFingerprint(mergeChecks)===checkFingerprint(finalMergeChecks),"gate collection changed during observation");
 assert(validateGate(p,run,jobs,finalHeadChecks,finalMergeChecks,policy.actions_integration_id)===result,"gate changed during observation");
 console.log("METADATA_VALID_" + result + "; staged observation only, never substitutes for Merge Gate.");
}
try {main()} catch (err) {console.error("Metadata authority blocked: "+err.message);process.exitCode=1;}
