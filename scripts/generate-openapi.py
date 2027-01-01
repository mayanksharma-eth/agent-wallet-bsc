import json
S={
 'Error':{'type':'object','required':['error'],'properties':{'error':{'type':'object','required':['code','message','requestId'],'properties':{k:{'type':'string'} for k in ['code','message','requestId']}}}},
 'PolicyConfiguration':{'type':'object','additionalProperties':False,'required':['maxSlippageBps','perTradeCap'],'properties':{'maxSlippageBps':{'type':'integer','minimum':0,'maximum':10000},'perTradeCap':{'type':'object','description':'Sell-token caps in token units. An absent token cannot be sold. Output tokens use the server allowlist.','additionalProperties':{'type':'string','pattern':r'^[0-9]{1,78}(\.[0-9]{1,18})?$'}},'routing':{'type':'string','enum':['best','split','competition'],'description':'Must match the configured server routing.'}}},
 'Policy':{'type':'object','required':['id','version','revoked','configuration'],'properties':{'id':{'type':'string'},'version':{'type':'integer','minimum':1},'revoked':{'type':'boolean'},'configuration':{'$ref':'#/components/schemas/PolicyConfiguration'}}},
 'IntentRequest':{'type':'object','additionalProperties':False,'required':['action','tokenIn','tokenOut','amount'],'properties':{'action':{'type':'string','enum':['swap','wrap','transfer'],'description':'Other actions receive a rejected preflight decision; only swap and wrap can execute.'},'tokenIn':{'type':'string'},'tokenOut':{'type':'string'},'amount':{'type':'string','pattern':r'^[0-9]{1,78}(\.[0-9]{1,18})?$'},'slippageBps':{'type':'integer','minimum':0,'maximum':10000}}},
 'PolicyDecision':{'type':'object','required':['policyId','policyVersion','allowed','reasons','stage','enforcement','marketQuoteChecked','walletAuthorizationRequired'],'properties':{'policyId':{'type':'string'},'policyVersion':{'type':'integer'},'allowed':{'type':'boolean'},'reasons':{'type':'array','items':{'type':'string'}},'stage':{'const':'preflight'},'enforcement':{'const':'application'},'marketQuoteChecked':{'const':False},'walletAuthorizationRequired':{'const':True}}},
 'Session':{'type':'object','required':['id','policyId','expiresAt'],'properties':{'id':{'type':'string'},'policyId':{'type':'string'},'expiresAt':{'type':'integer','description':'Unix seconds'}}},
 'SwapIntent':{'type':'object','required':['tokenIn','tokenOut','amountIn','minAmountOut','nonce','deadline','allowPartialFill'],'properties':{**{k:{'type':'string','pattern':'^0x[0-9a-fA-F]{40}$'} for k in ['tokenIn','tokenOut']},**{k:{'type':'string','pattern':'^[0-9]{1,78}$'} for k in ['amountIn','minAmountOut','nonce']},'deadline':{'type':'integer'},'allowPartialFill':{'type':'boolean'}}},
 'Simulation':{'type':'object','required':['received','tokenOut','minOut','route','reasons'],'properties':{'received':{'type':['string','null']},'tokenOut':{'type':'string'},'minOut':{'type':'string'},'route':{'type':'string'},'reasons':{'type':'array','items':{'type':'string'}}}},
 'Draft':{'type':'object','required':['id','wallet','intent','deadline'],'properties':{**{k:{'type':'string'} for k in ['id','tokenIn','tokenOut','amountIn','minOut','quotedOut','route','slippage','domain','wallet']},'partial':{'type':'boolean'},'deadline':{'type':'integer'},'intent':{'$ref':'#/components/schemas/SwapIntent'}}},
 'Trade':{'type':'object','description':'Existing Store.Trade record. txHash can contain comma-separated leg transaction hashes.','properties':{**{k:{'type':['string','null']} for k in ['tokenIn','tokenOut','amountIn','route','quotedOut','minAmountOut','realizedOut','nonce','txHash','reasons','wallet']},'id':{'type':'integer'},'createdAt':{'type':'string','format':'date-time'},'status':{'type':'string'}}},
 'ExecutionRecord':{'type':'object','required':['recordType','chainId','settlementStatus'],'properties':{'recordType':{'const':'application'},'chainId':{'const':31337},'settlementStatus':{'type':'string'},'trade':{'$ref':'#/components/schemas/Trade'},'message':{'type':'string'}}},
 'IntentResource':{'type':'object','required':['id','policyId','policyVersion','status','wallet','draft'],'properties':{'id':{'type':'string'},'policyId':{'type':'string'},'policyVersion':{'type':'integer'},'status':{'enum':['DRAFT','AUTHORIZED','EXECUTING','FILLED','PARTIAL','BLOCKED','UNKNOWN']},'wallet':{'type':'string'},'draft':{'$ref':'#/components/schemas/Draft'},'simulation':{'$ref':'#/components/schemas/Simulation'},'execution':{'$ref':'#/components/schemas/ExecutionRecord'}}},
 'AuthorizationPayload':{'type':'object','required':['domain','types','primaryType','message'],'properties':{'domain':{'type':'object','properties':{'name':{'const':'AgentWallet'},'version':{'const':'1'},'chainId':{'const':31337}}},'types':{'type':'object','additionalProperties':{'type':'array','items':{'type':'object','required':['name','type'],'properties':{'name':{'type':'string'},'type':{'type':'string'}}}}},'primaryType':{'const':'SwapIntent'},'message':{'$ref':'#/components/schemas/SwapIntent'}}},
 'Capabilities':{'type':'object','properties':{'analyticsEnabled':{'type':'boolean'},'environment':{'const':'sandbox'},'chainId':{'const':31337},'policyEnforcement':{'const':'application'},'walletAuthorization':{'const':'external_eip712_signature'},**{k:{'type':'array','items':{'type':'string'}} for k in ['supported','unavailable','executionProviders']},'tokens':{'type':'object','additionalProperties':{'type':'object','properties':{'address':{'type':'string'},'decimals':{'type':'integer'}}}},'routing':{'enum':['best','split','competition']}}}
}
S['ChainTransactionEvidence']={
 'type':'object','additionalProperties':False,
 'required':['transactionHash','from','to','operation','status','blockHash','blockNumber','gasUsed'],
 'properties':{
  'transactionHash':{'type':'string','pattern':'^0x[0-9a-fA-F]{64}$'},
  'from':{'type':['string','null'],'pattern':'^0x[0-9a-fA-F]{40}$'},
  'to':{'type':['string','null'],'pattern':'^0x[0-9a-fA-F]{40}$'},
  'operation':{'enum':['approval','execution','unknown']},
  'status':{'enum':['success','reverted','pending_or_unavailable']},
  'blockHash':{'type':['string','null'],'pattern':'^0x[0-9a-fA-F]{64}$'},
  'blockNumber':{'type':['string','null'],'pattern':'^[0-9]+$'},
  'gasUsed':{'type':['string','null'],'pattern':'^[0-9]+$'}}}
S['ChainEvidence']={
 'type':'object','additionalProperties':False,
 'description':'Historical RPC observations, not independently verified proofs. Includes observed approval, execution and cleanup transactions. A gas total is present only when every observed transaction has a mined receipt. Missing evidence never establishes that a transaction was not submitted.',
 'required':['source','chainId','observedAt','coverage','completeness','gasUsed','transactions'],
 'properties':{
  'source':{'const':'rpc'},'chainId':{'const':31337},'observedAt':{'type':'string','format':'date-time'},
  'coverage':{'const':'observed_transactions'},'completeness':{'enum':['complete','partial','unavailable']},
  'gasUsed':{'type':['string','null'],'pattern':'^[0-9]+$'},
  'transactions':{'type':'array','items':{'$ref':'#/components/schemas/ChainTransactionEvidence'}}}}
S['ExecutionRecord']['properties']['chainEvidence']={'$ref':'#/components/schemas/ChainEvidence'}
ref=lambda name:{'$ref':'#/components/schemas/'+name}
obj=lambda props,required=None:{'type':'object','additionalProperties':False,'required':list(props) if required is None else required,'properties':props}
paths={}
def add(path,method,operation,description,response,request=None,scope=None,idempotent=False):
 x={'operationId':operation,'summary':description,'security':[] if scope is None else [{'bearerAuth':[]}],'responses':{'200':{'description':'Success','headers':{'X-Request-ID':{'schema':{'type':'string'}}},'content':{'application/json':{'schema':response}}},**{str(n):{'description':d,'content':{'application/json':{'schema':ref('Error')}}} for n,d in [(400,'Invalid request'),(401,'Missing or expired credential'),(403,'Scope or origin denied'),(404,'Resource not found'),(409,'State, policy or idempotency conflict'),(410,'Session reference expired or redeemed'),(413,'Request too large'),(429,'Rate limited'),(502,'Unknown settlement or provider failure'),(503,'Backend unavailable')]}}}
 if scope:x['description']='Requires scope `'+scope+'`. Tenant ownership is checked independently.'
 params=[]
 if '{id}' in path:params.append({'in':'path','name':'id','required':True,'schema':{'type':'string','maxLength':80}})
 if idempotent:params.append({'in':'header','name':'Idempotency-Key','required':True,'schema':{'type':'string','pattern':'^[A-Za-z0-9._:-]{8,128}$'},'description':'Persisted per tenant/path/key. Do not change keys to retry an ambiguous execution.'})
 if params:x['parameters']=params
 if request is not None:x['requestBody']={'required':True,'content':{'application/json':{'schema':request}}}
 paths.setdefault('/v1'+path,{})[method]=x
add('/analytics/events','post','recordAnalyticsEvent','Optional name-only aggregate event; disabled by default',obj({'accepted':{'type':'boolean'}}),obj({'event':{'enum':['landing_page_view','policy_playground_started','developer_mode_opened','sdk_example_copied','api_access_requested']}}))
add('/health','get','health','Application liveness; does not assert RPC readiness',obj({'status':{'const':'ok'},'version':{'const':'v1'},'environment':{'const':'sandbox'},'chainReadiness':{'const':'not_checked'}}))
add('/networks','get','networks','Configured sandbox chain',obj({'networks':{'type':'array','items':obj({'chainId':{'const':31337},'name':{'type':'string'},'production':{'const':False}})}}))
add('/capabilities','get','capabilities','Implemented capabilities and unavailable features',ref('Capabilities'))
add('/openapi.json','get','openapi','This API specification',{'type':'object'})
add('/sandbox/sessions','post','createSandboxSession','Create an isolated policy-locked fork session',obj({'session':ref('Session'),'redirectUrl':{'type':'string','format':'uri'},'referenceExpiresIn':{'const':300},'mode':{'const':'policy_locked'}}),obj({'policy':ref('PolicyConfiguration')}))
add('/sandbox/sessions/claim','post','claimSandboxSession','Redeem a reference once; reference expires in five minutes',obj({'session':ref('Session'),'token':{'type':'string','description':'Policy-locked session credential. Wallet signatures still required. Keep out of logs and URLs.'},'scopes':{'type':'array','items':{'type':'string'}}}),obj({'reference':{'type':'string','pattern':'^[a-f0-9]{64}$'}}))
add('/policies','post','createPolicy','Create tenant policy',ref('Policy'),ref('PolicyConfiguration'),'policies:write',True)
add('/policies/{id}','get','getPolicy','Read a tenant policy',ref('Policy'),scope='policies:read')
add('/policies/{id}','patch','updatePolicy','Replace policy configuration using optimistic concurrency',ref('Policy'),obj({'version':{'type':'integer','minimum':1},'configuration':ref('PolicyConfiguration')}),'policies:write',True)
add('/policies/{id}/revoke','post','revokePolicy','Revoke policy and invalidate future intent admission',ref('Policy'),obj({'version':{'type':'integer','minimum':1}}),'policies:write',True)
add('/policies/{id}/evaluate','post','evaluatePolicy','Read-only policy preflight; no market quote or wallet authorization',ref('PolicyDecision'),obj({'intent':ref('IntentRequest')}),'policies:evaluate')
add('/intents','post','createIntent','Draft an external-wallet swap or wrap on the fork',ref('IntentResource'),obj({'policyId':{'type':'string'},'wallet':{'type':'string','pattern':'^0x[0-9a-fA-F]{40}$'},'intent':ref('IntentRequest')}),'intents:write',True)
add('/intents/{id}','get','getIntent','Read intent and execution status',ref('IntentResource'),scope='intents:read')
add('/intents/{id}/simulate','post','simulateIntent','Dry run the original draft through WalletService',ref('Simulation'),obj({}),'intents:simulate',True)
add('/intents/{id}/authorize','post','authorizeIntent','Prepare EIP-712 payload or submit the named wallet signature',{'oneOf':[obj({'id':{'type':'string'},'wallet':{'type':'string'},'status':{'type':'string'},'typedData':ref('AuthorizationPayload')}),obj({'id':{'type':'string'},'status':{'const':'AUTHORIZED'}})]},obj({'signature':{'type':'string','pattern':'^0x[0-9a-fA-F]{130}$'}},[]),'intents:authorize',True)
add('/intents/{id}/execute','post','executeIntent','Execute once; never blindly retry a financial mutation',ref('IntentResource'),obj({}),'intents:execute',True)
add('/executions','get','listExecutions','List tenant application execution records',obj({'items':{'type':'array','items':ref('IntentResource')},'offset':{'type':'integer'},'limit':{'type':'integer'},'hasMore':{'type':'boolean'}}),scope='executions:read')
paths['/v1/executions']['get']['parameters']=[{'in':'query','name':'offset','schema':{'type':'integer','minimum':0,'maximum':1000000,'default':0}},{'in':'query','name':'limit','schema':{'type':'integer','minimum':1,'maximum':100,'default':20}}]
for path in ['/executions/{id}','/executions/{id}/receipt']:add(path,'get','getReceipt' if path.endswith('receipt') else 'getExecution','Read tenant application record and captured RPC transaction evidence',ref('IntentResource'),scope='executions:read')

# Developer account ownership and disposable-fork onboarding.
address_schema={'type':'string','pattern':'^0x[0-9a-fA-F]{40}$'}
S['OwnershipChallenge']=obj({'id':{'type':'string'},'wallet':address_schema,'message':{'type':'string','description':'Review and sign this exact ownership-only message using personal_sign. It grants no spending authority.'},'expiresAt':{'type':'integer'}})
app_scopes=['policies:read','policies:write','policies:evaluate','intents:read','intents:write','intents:simulate','intents:authorize','intents:execute','executions:read']
scope_array={'type':'array','minItems':1,'uniqueItems':True,'items':{'enum':app_scopes}}
S['DeveloperKey']=obj({'id':{'type':'string'},'name':{'type':'string','maxLength':80},'scopes':scope_array,'kind':{'const':'application'},'createdAt':{'type':'integer'},'expiresAt':{'type':'integer'},'revoked':{'type':'boolean'}})
S['FundingStatus']={'type':'object','required':['status','chainId'],'properties':{'status':{'enum':['NOT_REQUESTED','PENDING','FUNDED','UNKNOWN','RESET']},'chainId':{'const':31337},'wallet':address_schema,'forkBlock':{'type':'integer'},'nativeBalance':{'type':'string'},'wrappedAmount':{'type':'string'},'transactionHashes':{'type':'array','items':{'type':'string','pattern':'^0x[0-9a-fA-F]{64}$'}}},'description':'One admission per session and wallet/fork. UNKNOWN must be inspected, never blindly retried. Test assets have no value and disappear when the private fork resets.'}
proof_request=obj({'challengeId':{'type':'string','maxLength':64},'signature':{'type':'string','pattern':'^0x[0-9a-fA-F]{130}$'}})
add('/auth/challenge','post','walletSignInChallenge','Create a five-minute domain/chain-bound EOA ownership challenge',ref('OwnershipChallenge'),obj({'wallet':address_schema}))
add('/auth/verify','post','verifyWalletOwnership','Consume an EOA ownership proof once; return a one-hour management session',obj({'token':{'type':'string','description':'Management credential; do not log or put in a URL.'},'wallet':address_schema,'expiresAt':{'type':'integer'},'scopes':{'type':'array','items':{'type':'string'}}}),proof_request)
add('/auth/logout','post','signOut','Revoke the current management session',obj({'signedOut':{'const':True}}),obj({}),'keys:manage')
add('/keys','get','listDeveloperKeys','List own application key metadata without secrets',obj({'items':{'type':'array','items':ref('DeveloperKey')},'offset':{'type':'integer'},'limit':{'type':'integer'},'hasMore':{'type':'boolean'}}),scope='keys:manage')
paths['/v1/keys']['get']['parameters']=paths['/v1/executions']['get']['parameters']
add('/keys','post','createDeveloperKey','Create a scoped 1–90 day application key; secret shown once',obj({'token':{'type':'string','description':'Shown once; only its digest is persisted. Save directly to your secret manager.'},'key':ref('DeveloperKey')}),obj({'name':{'type':'string','minLength':1,'maxLength':80},'scopes':scope_array,'expiresInDays':{'type':'integer','minimum':1,'maximum':90}}),'keys:manage',True)
paths['/v1/keys']['post']['description']='Requires keys:manage. Application keys cannot receive this scope. Reusing the creation key returns 409, never a cached secret. If the original response was lost, list and revoke that credential before creating another.'
paths['/v1/keys']['post']['parameters'][0]['description']='One-time credential creation admission. No plaintext secret is cached.'
add('/keys/{id}/revoke','post','revokeDeveloperKey','Immediately revoke an own application key',obj({'id':{'type':'string'},'revoked':{'const':True}}),obj({}),'keys:manage',True)
add('/sandbox/funding/challenge','post','forkFundingChallenge','Challenge ownership of an external EOA for disposable fork funds',ref('OwnershipChallenge'),obj({'wallet':address_schema}),'sandbox:fund')
add('/sandbox/funding','post','fundSandboxWallet','Fund the proven external wallet from a separate disposable fork account',ref('FundingStatus'),proof_request,'sandbox:fund',True)
add('/sandbox/funding','get','getSandboxFunding','Retrieve this guest session funding admission/status',ref('FundingStatus'),scope='sandbox:fund')
S['PolicyConstraints']=obj({
 'dailyTokenCap':{'type':'object','description':'Optional exact token-unit daily caps. Empty object disables daily caps. With any entries, omitted inputs cannot be sold.','additionalProperties':{'type':'string','pattern':r'^[0-9]{1,78}(\.[0-9]{1,18})?$'}},
 'allowedOutputTokens':{'type':['array','null'],'uniqueItems':True,'items':{'type':'string'},'description':'Configured symbols or addresses normalized to symbols. Null/omitted permits all configured outputs; [] denies all.'},
 'allowedProtocols':{'type':['array','null'],'uniqueItems':True,'items':{'type':'string'},'description':'Exact executionProviders names, plus WBNB.deposit for wrapping. Null/omitted permits configured providers; [] denies all. Applied to actual routes at draft, simulation and execution.'}},[])
S['PolicyConstraintsResource']=obj({'policyId':{'type':'string'},'policyVersion':{'type':'integer','minimum':1},'constraints':ref('PolicyConstraints')})
raw_totals={'type':'object','additionalProperties':{'type':'string','pattern':'^[0-9]+$'}}
S['PolicySpending']=obj({'policyId':{'type':'string'},'utcDay':{'type':'string','format':'date'},'accounting':{'const':'authorized_input_maximum'},'units':{'const':'raw_token_units'},'held':raw_totals,'committed':raw_totals,'unresolvedHoldsCarryForward':{'const':True}})
add('/policies/{id}/constraints','get','getPolicyConstraints','Read optional daily token/output/protocol constraints',ref('PolicyConstraintsResource'),scope='policies:read')
add('/policies/{id}/constraints','patch','updatePolicyConstraints','Replace optional constraints and increment policy version; existing basic updates preserve them',ref('PolicyConstraintsResource'),obj({'version':{'type':'integer','minimum':1},'constraints':ref('PolicyConstraints')}),'policies:write',True)
add('/policies/{id}/spending','get','getPolicySpending','Read conservative authorized-input accounting; not actual spend or balances',ref('PolicySpending'),scope='policies:read')
paths['/v1/sandbox/sessions']['post']['requestBody']['content']['application/json']['schema']['properties']['constraints']=ref('PolicyConstraints')
usd_limit={'type':['string','null'],'pattern':r'^[0-9]{1,12}(\.[0-9]{1,6})?$','description':'Oracle-reference USD input limit, exact to 6 decimals. Null disables it. Missing/stale/uncovered prices block admission.'}
S['PolicyConstraints']['properties'].update({'maxTradeUSD':usd_limit,'dailyLimitUSD':usd_limit})
S['PolicySpending']['properties']['usd']=obj({'units':{'const':'micro_usd'},'held':{'type':'string','pattern':'^[0-9]+$'},'committed':{'type':'string','pattern':'^[0-9]+$'},'unvaluedAdmissions':{'type':'integer','minimum':0}})
S['UsdPrice']=obj({**{k:{'type':'string'} for k in ['feed','description','answer','roundId','blockNumber','blockHash']},**{k:{'type':'integer'} for k in ['decimals','updatedAt','observedAt','blockTimestamp','maxAgeSeconds']}})
S['UsdQuote']=obj({'token':{'type':'string'},'amountRaw':{'type':'string'},'usdMicro':{'type':'string'},'price':ref('UsdPrice'),'sourceChainId':{'const':56}})
S['SpendingAdmission']=obj({'utcDay':{'type':'string','format':'date'},'token':{'type':'string'},'amountRaw':{'type':'string'},'state':{'enum':['HELD','COMMITTED','RELEASED']},'usdMicro':{'type':'string'},'valuation':ref('UsdQuote')},['utcDay','token','amountRaw','state'])
S['IntentResource']['properties']['spendingAdmission']=ref('SpendingAdmission')
S['Capabilities']['properties']['usdValuation']=obj({'sourceChainId':{'const':56},'configured':{'type':'boolean'},'tokens':{'type':'array','items':{'type':'string'}},'basis':{'const':'live_oracle_reference_input'},'freshnessRequired':{'const':True}})
spec={'openapi':'3.1.0','info':{'title':'Mandate Sandbox Developer API','version':'1.3.0','description':'Fork-only adapters to existing services. No production wallet support, tenant orders or cryptographically verifiable receipts. Sessions are policy-locked; execution requires the external wallet signature. All requests are limited to 64 KiB. Public traffic is limited to 20/min/address and credentials to 120/min/tenant in one process.'},'servers':[{'url':'https://demo.mandate.fund','description':'Public private-fork sandbox, chain 31337.'},{'url':'http://localhost:8080','description':'Local fork backend.'}],'security':[{'bearerAuth':[]}],'paths':paths,'components':{'securitySchemes':{'bearerAuth':{'type':'http','scheme':'bearer','description':'Provisioned scoped API credential or policy-locked session credential. Never a wallet key.'}},'schemas':S}}
with open('src/main/resources/static/developer-openapi.json','w') as f:json.dump(spec,f,indent=2);f.write('\n')
