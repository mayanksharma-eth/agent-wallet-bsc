'use strict';
// Receives the existing session API and wallet context; never stores credentials or signatures.
window.MandateOrderUI = Object.freeze({ create({ api, context, lockFinancial }) {
  const $ = id => document.getElementById(id), rows = new Map();
  const uncertain = new Set(['APPROVING','EXECUTING','CANCELLING','UNKNOWN','RESET']);
  let capabilities, selected, busy = false, externalBusy = false, storageKey, journal = {};
  const same = (a,b) => typeof a === 'string' && typeof b === 'string' && a.toLowerCase() === b.toLowerCase();
  const ownedWallet = row => row && same(row.order.signer,context().walletAddress);
  function remember() { sessionStorage.setItem(storageKey,JSON.stringify(journal)); }
  function operation(id,phase) {
    const key = id + ':' + phase;
    if (journal[key]) throw new Error('This operation was already attempted. Retrieve status and reconcile evidence; it will not be submitted again.');
    const value = crypto.randomUUID(); journal[key] = value; remember(); return value;
  }
  function render() {
    const connected = Boolean(context().walletAddress && context().walletProvider);
    const enabled = capabilities?.orders?.enabled === true;
    const working = busy || externalBusy;
    const blocked = [...rows.values()].some(row=>ownedWallet(row) && uncertain.has(row.status));
    $('orderFields').disabled = !enabled || !connected || working || blocked || !$('orderTokenIn').options.length || !$('orderTokenOut').options.length;
    $('loadOrderOracles').disabled = !enabled || busy;
    $('loadOrders').disabled = !enabled || busy;
    $('orderSelection').disabled = !rows.size || working;
    $('signOrder').disabled = working || !ownedWallet(selected) || selected.status !== 'DRAFT';
    $('activateOrder').disabled = working || !ownedWallet(selected) || selected.status !== 'AUTHORIZED' || Boolean(journal[selected.id+':activation']);
    $('cancelOrder').disabled = working || !ownedWallet(selected) || !['DRAFT','AUTHORIZED','OPEN','UNKNOWN'].includes(selected.status) || Boolean(journal[selected.id+':cancellation']);
    $('refreshOrder').disabled = !selected || busy;
    $('reconcileOrder').disabled = !selected || busy || !capabilities?.reconciliation?.enabled;
    $('orderAvailability').textContent = !enabled ? 'Tenant orders are disabled on this backend. Your swap/wrap controls remain available.'
      : !connected ? 'Connect an external fork wallet or create a disposable browser wallet to draft an order.'
      : blocked ? 'This wallet has an unresolved order. Retrieve status or reconcile its evidence before another financial operation.'
      : 'Tenant orders enabled. The selected wallet must explicitly sign; an API credential alone cannot authorize a fill.';
  }
  function show(row) {
    if (!row || !/^[1-9][0-9]*$/.test(row.id) || !row.order) throw new Error('An invalid order response was received.');
    rows.set(row.id,row); selected = row;
    $('orderSelection').replaceChildren(...[...rows.values()].map(item=>{
      const option=document.createElement('option'); option.value=item.id; option.textContent='#'+item.id+' · '+item.order.orderType+' · '+item.status+' · '+item.order.signer; return option;
    }));
    $('orderSelection').value=row.id; $('orderReceipt').textContent=JSON.stringify(row,null,2); render();
  }
  async function run(work,readOnly=false) {
    if (busy || externalBusy && !readOnly) return;
    busy=true; if (!readOnly) lockFinancial(true); render();
    try { await work(); }
    catch(error) { $('orderMessage').textContent=error.message+' No action was automatically retried. Retrieve order status before further action.'; }
    finally { busy=false; if (!readOnly) lockFinancial(false); render(); }
  }
  async function walletSnapshot(row) {
    const current=context(), provider=current.walletProvider, wallet=current.walletAddress;
    if (!provider || !wallet || row && !same(row.order.signer,wallet)) throw new Error('Connect the exact wallet named in the selected order.');
    if (String(await provider.request({method:'eth_chainId'})).toLowerCase() !== '0x7a69') throw new Error('Select private fork chain 31337.');
    const accounts=await provider.request({method:'eth_accounts'});
    if (!Array.isArray(accounts) || !same(accounts[0],wallet)) throw new Error('Wallet account changed. Reconnect before authorizing an order.');
    return {provider,wallet};
  }
  async function signed(row,prepared,cancellation) {
    const snapshot=await walletSnapshot(row), data=prepared.typedData, o=row.order;
    if (!same(prepared.wallet,snapshot.wallet)) throw new Error('The prepared authorization names a different wallet.');
    MandateSandboxWallet.assertOrderTypedData(data,{wallet:snapshot.wallet,settlement:row.settlement});
    const equal=(a,b)=>String(a).toLowerCase()===String(b).toLowerCase();
    if (cancellation) {
      if (data.primaryType!=='CancelOrder' || !equal(data.message.orderId,row.id) || !equal(data.message.orderNonce,o.nonce)) throw new Error('Cancellation terms changed. Retrieve the selected order again.');
    } else {
      const p=data.message.permitted,w=data.message.witness;
      if (data.primaryType!=='PermitWitnessTransferFrom' || !equal(p.token,o.tokenIn) || !equal(p.amount,o.amountIn) || !equal(data.message.nonce,o.nonce) || !equal(data.message.deadline,o.deadline)
          || !equal(w.tokenOut,o.tokenOut) || !equal(w.minAmountOut,o.minAmountOut) || !equal(w.oracle,o.oracle) || !equal(w.triggerPrice,o.triggerPrice)
          || w.orderType!==(o.orderType==='LIMIT'?0:1) || w.direction!==(o.direction==='ABOVE'?0:1)) throw new Error('Authorization differs from the reviewed immutable order. Retrieve status again.');
    }
    $('orderReceipt').textContent=JSON.stringify({order:row,authorization:data},null,2);
    const signature=await snapshot.provider.request({method:'eth_signTypedData_v4',params:[snapshot.wallet,JSON.stringify(data)]});
    const after=await walletSnapshot(row);
    if (after.provider!==snapshot.provider || !same(after.wallet,snapshot.wallet)) throw new Error('The wallet changed during signing. Nothing was submitted.');
    MandateSandboxWallet.assertOrderTypedData(data,{wallet:snapshot.wallet,settlement:row.settlement});
    return signature;
  }
  function updatePriceTokens() {
    const input=$('orderTokenIn').value,output=$('orderTokenOut').value,previous=$('orderPriceToken').value;
    $('orderPriceToken').replaceChildren(...[...new Set([input,output])].filter(Boolean).map(token=>{
      const option=document.createElement('option');option.value=token;option.textContent=token+' price in '+(token===input?output:input);return option;
    }));
    $('orderPriceToken').value=[input,output].includes(previous)?previous:input;
  }
  $('orderTokenIn').addEventListener('change',updatePriceTokens);$('orderTokenOut').addEventListener('change',updatePriceTokens);
  $('orderType').addEventListener('change',()=>{$('orderDirection').value=$('orderType').value==='STOP_LOSS'?'drops':'rises';});
  $('orderTriggerMode').addEventListener('change',()=>{
    $('orderTriggerLabel').firstChild.textContent=$('orderTriggerMode').value==='percent'?'Trigger percentage (greater than 0, under 100)':'Exact trigger price in the quoted token';
  });
  $('orderForm').addEventListener('submit',event=>{event.preventDefault();run(async()=>{
    if (!capabilities?.orders?.enabled) throw new Error('Tenant orders are disabled.');
    const snapshot=await walletSnapshot(), policy=context().policy;
    const order={orderType:$('orderType').value,tokenIn:$('orderTokenIn').value,tokenOut:$('orderTokenOut').value,amount:$('orderAmount').value,priceToken:$('orderPriceToken').value,direction:$('orderDirection').value,slippageBps:Number($('orderSlippage').value)};
    order[$('orderTriggerMode').value==='percent'?'triggerChangePercent':'triggerPrice']=$('orderTrigger').value;
    const row=await api('/orders',{policyId:policy.id,wallet:snapshot.wallet,order,expiresInSeconds:Number($('orderExpiry').value),allowImmediateTrigger:$('orderImmediate').checked});
    show(row);$('orderMessage').textContent='Unsigned draft created. Review the raw amounts, output floor, oracle, trigger, deadline and wallet before signing.';
  });});
  $('loadOrderOracles').addEventListener('click',()=>run(async()=>{
    $('orderOracles').hidden=false;$('orderOracles').textContent=JSON.stringify(await api('/orders/oracles'),null,2);
    $('orderMessage').textContent='These are the backend’s current allowlisted TWAP observations. Unavailable pools cannot authorize a trigger.';
  },true));
  $('loadOrders').addEventListener('click',()=>run(async()=>{
    const result=await api('/orders?limit=50'),previous=selected?.id;rows.clear();
    for(const row of result.items)rows.set(row.id,row);
    selected=rows.get(previous)||result.items[0];
    if(selected)show(selected);else{$('orderSelection').replaceChildren();$('orderReceipt').textContent='';}
    $('orderMessage').textContent=result.items.length?'Loaded this tenant’s latest '+result.items.length+' orders. Select one to inspect.':'This session has no orders.';
  },true));
  $('orderSelection').addEventListener('change',()=>{const row=rows.get($('orderSelection').value);if(row)show(row);});
  $('signOrder').addEventListener('click',()=>run(async()=>{
    const row=selected;if(!row||row.status!=='DRAFT')throw new Error('Select an unsigned draft first.');
    const prepared=await api('/orders/'+row.id+'/authorize',{}),signature=await signed(row,prepared,false);
    await api('/orders/'+row.id+'/authorize',{signature});show(await api('/orders/'+row.id));
    $('orderMessage').textContent='External wallet authorization accepted. Review activation separately; signing alone does not activate the solver.';
  }));
  function confirmActivation(row) {
    const dialog=$('orderActivationReview');$('orderActivationDetails').textContent=JSON.stringify(row,null,2);
    return new Promise(resolve=>{
      function finish(value){$('confirmOrderActivation').removeEventListener('click',yes);$('declineOrderActivation').removeEventListener('click',no);dialog.removeEventListener('cancel',cancel);dialog.close();$('orderActivationDetails').textContent='';resolve(value);}
      function yes(event){if(event.isTrusted)finish(true);}function no(){finish(false);}function cancel(event){event.preventDefault();finish(false);}
      $('confirmOrderActivation').addEventListener('click',yes);$('declineOrderActivation').addEventListener('click',no);dialog.addEventListener('cancel',cancel);dialog.showModal();
    });
  }
  $('activateOrder').addEventListener('click',()=>run(async()=>{
    const row=selected;if(!row||row.status!=='AUTHORIZED')throw new Error('Select an authorized inactive order.');
    if(!await confirmActivation(row)){$('orderMessage').textContent='Activation declined. The order remains inactive.';return;}
    await walletSnapshot(row);const key=operation(row.id,'activation');
    $('orderMessage').textContent='Activation admitted once. Setting the exact allowance and reserving the authorized input budget…';
    show(await api('/orders/'+row.id+'/activate',{},key));
    $('orderMessage').textContent='Order status: '+selected.status+'. An OPEN order may fill automatically. Retrieve status for updated receipt evidence.';
  }));
  $('cancelOrder').addEventListener('click',()=>run(async()=>{
    const row=selected;if(!row)throw new Error('Select an order first.');await walletSnapshot(row);
    if(uncertain.has(row.status)&&row.status!=='UNKNOWN')throw new Error('Reconcile this interrupted operation before cancellation.');
    let prepared;
    if(['DRAFT','AUTHORIZED'].includes(row.status)) {
      const key=operation(row.id,'cancellation');prepared=await api('/orders/'+row.id+'/cancel',{},key);
      if(prepared.typedData){delete journal[row.id+':cancellation'];remember();} // Definitive preparation-only response: another tab activated this order.
    } else prepared=await api('/orders/'+row.id+'/cancel',{});
    if(prepared.typedData) {
      const signature=await signed(row,prepared,true),key=operation(row.id,'cancellation');
      show(await api('/orders/'+row.id+'/cancel',{challengeId:prepared.challengeId,signature},key));
    } else show(prepared);
    $('orderMessage').textContent='Cancellation result: '+selected.status+'. Only confirmed invalidation/expiry releases the hold; a matching fill commits spending.';
  }));
  $('refreshOrder').addEventListener('click',()=>run(async()=>{
    if(selected){show(await api('/orders/'+selected.id));$('orderMessage').textContent='Retrieved order status: '+selected.status+'. No transaction was submitted.';}
  },true));
  $('reconcileOrder').addEventListener('click',()=>run(async()=>{
    if(selected){const result=await api('/orders/'+selected.id+'/reconcile',{});show(await api('/orders/'+selected.id));$('orderMessage').textContent='Read-only reconciliation: '+result.reconciliation.outcome+'. No transaction was submitted.';}
  },true));
  return Object.freeze({
    configure(value) {
      capabilities=value;storageKey='mandate-order-operations:'+context().session.id;
      try{journal=JSON.parse(sessionStorage.getItem(storageKey)||'{}');if(!journal||typeof journal!=='object'||Array.isArray(journal)||Object.entries(journal).some(([k,v])=>!/^\d+:(activation|cancellation)$/.test(k)||typeof v!=='string'||!/^[-a-zA-Z0-9]{8,128}$/.test(v)))throw new Error();}
      catch{capabilities={...value,orders:{enabled:false}};$('orderMessage').textContent='The saved operation journal is unreadable. Inspect existing orders through the API before using another browser session.';}
      const tokens=Object.keys(value.tokens),sell=tokens.filter(token=>Object.hasOwn(context().policy.configuration.perTradeCap,token));
      for(const [id,options] of [['orderTokenIn',sell],['orderTokenOut',tokens]])$(id).replaceChildren(...options.map(token=>{const option=document.createElement('option');option.value=token;option.textContent=token;return option;}));
      $('orderTokenIn').value=sell.includes('WBNB')?'WBNB':sell[0]||'';$('orderTokenOut').value=tokens.includes('USDT')?'USDT':tokens[0]||'';
      $('orderSlippage').value=context().policy.configuration.maxSlippageBps;updatePriceTokens();render();
    },
    setBusy(value){externalBusy=value;render();},walletChanged(){render();},
  });
} });
