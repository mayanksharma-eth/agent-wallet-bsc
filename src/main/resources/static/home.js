'use strict';
(() => {
  const $=id=>document.getElementById(id);let capabilities,busy=false;
  // A supplied handoff stays in the fragment and is removed before navigation.
  if(/^#session=[a-f0-9]{64}$/.test(location.hash)){
    const handoff=location.hash;history.replaceState(null,'',location.pathname);location.replace('/sandbox.html'+handoff);return;
  }
  const decimal=value=>/^[0-9]{1,78}(\.[0-9]{1,18})?$/.test(value);
  async function api(path,body){
    const response=await fetch('/v1'+path,{method:body===undefined?'GET':'POST',headers:body===undefined?{}:{'Content-Type':'application/json'},body:body===undefined?undefined:JSON.stringify(body),credentials:'omit',redirect:'error',cache:'no-store',signal:AbortSignal.timeout(20000)});
    const value=await response.json();
    if(!response.ok)throw new Error(value.error?.message||'The sandbox API is unavailable. Try again after checking its status.');return value;
  }
  function budgets(){
    $('homeDailyFields').hidden=!$('homeDailyEnabled').checked;for(const field of $('homeDailyFields').querySelectorAll('input'))field.disabled=!$('homeDailyEnabled').checked;
    $('homeUsdFields').hidden=!$('homeUsdEnabled').checked;for(const field of $('homeUsdFields').querySelectorAll('input'))field.disabled=!$('homeUsdEnabled').checked;
  }
  $('homeDailyEnabled').addEventListener('change',budgets);$('homeUsdEnabled').addEventListener('change',budgets);
  $('homePolicyForm').addEventListener('submit',async event=>{
    event.preventDefault();if(busy||!capabilities)return;busy=true;let navigating=false;$('homePolicyFields').disabled=true;$('homeError').hidden=true;$('startPolicySession').textContent='Creating your isolated session…';
    try{
      const caps={WBNB:$('homeWbnbCap').value,BNB:$('homeBnbCap').value,USDT:$('homeUsdtCap').value};
      const daily=$('homeDailyEnabled').checked?{WBNB:$('homeDailyWbnb').value,BNB:$('homeDailyBnb').value,USDT:$('homeDailyUsdt').value}:{};
      if([...Object.values(caps),...Object.values(daily)].some(value=>!decimal(value)))throw new Error('Enter exact decimal token amounts with at most 18 decimal places.');
      const slippage=Number($('homeSlippage').value);if(!Number.isInteger(slippage)||slippage<0||slippage>10000)throw new Error('Slippage must be an integer from 0 to 10000 basis points.');
      const usd=$('homeUsdEnabled').checked;if(usd&&(!capabilities.usdValuation?.configured||!decimal($('homeMaxUsd').value)||!decimal($('homeDailyUsd').value)))throw new Error('USD budgets need a configured oracle and exact decimal values.');
      const provider=$('homeProvider').value,outputs=$('homeOutputs').value;
      const result=await api('/sandbox/sessions',{policy:{maxSlippageBps:slippage,perTradeCap:caps,routing:capabilities.routing},constraints:{dailyTokenCap:daily,allowedOutputTokens:outputs?outputs.split(','):null,allowedProtocols:provider?[provider,'WBNB.deposit']:null,maxTradeUSD:usd?$('homeMaxUsd').value:null,dailyLimitUSD:usd?$('homeDailyUsd').value:null}});
      const redirect=new URL(result.redirectUrl,location.origin);
      if(redirect.origin!==location.origin||redirect.pathname!=='/sandbox.html'||redirect.search||!/^#session=[a-f0-9]{64}$/.test(redirect.hash)||result.mode!=='policy_locked')throw new Error('The backend returned an unexpected session destination. No wallet was connected or funded.');
      location.assign(redirect.href);navigating=true;
    }catch(error){$('homeError').textContent=error.message+' No request was automatically retried.';$('homeError').hidden=false;}
    finally{if(!navigating){busy=false;$('homePolicyFields').disabled=false;$('startPolicySession').textContent='Start policy & order session →';budgets();}}
  });
  async function initialize(){
    try{
      try{const saved=JSON.parse(sessionStorage.getItem('mandate-sandbox')||'null');if(saved&&typeof saved.credential==='string'&&saved.credential.length>=16&&Number.isSafeInteger(saved.session?.expiresAt)&&saved.session.expiresAt*1000>Date.now())$('resumeSession').hidden=false;}catch{/* A fresh session does not require a prior browser session. */}
      const value=await api('/capabilities');if(value.environment!=='sandbox'||value.chainId!==31337||!value.supported?.includes('isolated_policy_sessions'))throw new Error('This entry point requires the private fork sandbox, chain 31337.');
      if(!['WBNB','USDT'].every(token=>value.tokens?.[token]))throw new Error('The default policy tokens are unavailable on this backend.');capabilities=value;
      $('homeProvider').replaceChildren(...['',...value.executionProviders].map(name=>{const option=document.createElement('option');option.value=name;option.textContent=name||'All configured providers';return option;}));$('homeProvider').value=value.executionProviders.includes('PancakeSwap V2')?'PancakeSwap V2':'';
      $('homeUsdEnabled').disabled=!value.usdValuation?.configured;budgets();
      const features=['Policy-bound swap/wrap simulation and execution',value.orders?.enabled?'LIMIT and STOP_LOSS order controls':'Tenant orders disabled on this backend',value.safe?.enabled?'Safe owner authorization through HTTP / MCP':'Safe execution disabled on this backend',value.mcp?.enabled?'Scoped tenant MCP and developer API':'Developer API; tenant MCP disabled',value.reconciliation?.enabled?'Read-only settlement reconciliation and receipt evidence':'Captured execution receipt evidence'];
      $('homeFeatures').replaceChildren(...features.map(text=>{const item=document.createElement('li');item.textContent=text;return item;}));
      $('homePolicyFields').disabled=false;$('homeStatus').textContent='Sandbox API connected. Start a session below to open your wallet and order controls.';
    }catch(error){$('homeStatus').textContent=error.message;$('homeError').textContent='Session creation is unavailable. The developer guide and shared trading demo remain accessible.';$('homeError').hidden=false;}
  }
  initialize();
})();
