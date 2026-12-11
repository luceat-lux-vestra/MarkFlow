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

function readGateChecks(api,ref){
 const pageSize=100,maxPages=5;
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

function candidates(p,workflowId,runs){
 assert(Number.isSafeInteger(workflowId)&&workflowId>0,"invalid workflow identity");
 const matches=complete(runs,"workflow_runs").filter(x=>x.workflow_id===workflowId&&x.path===".github/workflows/build.yml"&&x.event==="pull_request"&&x.head_sha===p.head&&x.repository?.id===p.baseRepo&&x.head_repository?.id===p.headRepo);
 assert(matches.length>0&&matches.length<=20,"no bounded exact-head producer inventory");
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
  assert(generic[0].conclusion==="success"&&declared[0].conclusion==="success"&&["opened","synchronize","reopened","ready_for_review"].some(action=>declared[0].name===marker(p,merge,action,run.run_attempt)),"latest candidate has no exact executed product identity");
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
function main() {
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
