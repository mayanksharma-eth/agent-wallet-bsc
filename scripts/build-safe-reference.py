"""Regenerate pinned Safe identities and our reproducible private-fork checkpoint.

Run npm ci --ignore-scripts in contracts/, then forge build --skip test --skip
script with contracts/foundry.toml before this script. No network RPC is used.
"""
import json
import os
from pathlib import Path
import subprocess

root=Path(__file__).resolve().parents[1]
artifacts=root/'contracts/node_modules/@safe-global/safe-contracts/build/artifacts/contracts'
deployments=root/'contracts/node_modules/@safe-global/safe-deployments/src/assets/v1.4.1'

def keccak(value):
    return subprocess.check_output(['cast','keccak',value],text=True,env={**os.environ,'FOUNDRY_DISABLE_NIGHTLY_WARNING':'1'}).strip()

checkpoint=json.loads((root/'contracts/out/MandateSafeCheckpoint.sol/MandateSafeCheckpoint.json').read_text())
(root/'src/main/resources/MandateSafeCheckpoint.bin').write_text(checkpoint['bytecode']['object']+'\n')
hashes=[]
for name,relative in [('safe','Safe.sol/Safe.json'),('safe_l2','SafeL2.sol/SafeL2.json')]:
    reference=json.loads((deployments/(name+'.json')).read_text())['deployments']['canonical']['codeHash']
    actual=keccak(json.loads((artifacts/relative).read_text())['deployedBytecode'])
    assert reference==actual,'Pinned artifact must match the canonical Safe deployment'
    hashes.append(actual)
multi=json.loads((deployments/'multi_send_call_only.json').read_text())['deployments']['canonical']
proxy=json.loads((artifacts/'proxies/SafeProxy.sol/SafeProxy.json').read_text())
config={'safeVersion':'1.4.1','contractsPackage':'@safe-global/safe-contracts@1.4.1-2','deploymentsPackage':'@safe-global/safe-deployments@1.37.68',
        'safeProxyRuntimeHash':keccak(proxy['deployedBytecode']),'safeSingletonRuntimeHashes':sorted(hashes),
        'multiSendAddress':multi['address'],'multiSendRuntimeHash':multi['codeHash'],
        'checkpointRuntimeHash':keccak(checkpoint['deployedBytecode']['object'])}
(root/'src/main/resources/safe-contracts.json').write_text(json.dumps(config,indent=2)+'\n')
print('Safe identities and private-fork checkpoint regenerated from pinned inputs.')
