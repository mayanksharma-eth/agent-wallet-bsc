'use strict';
document.getElementById('quickstart').textContent = 'import { Mandate } from "@mayanksharma0056/sdk";\n\nconst mandate = new Mandate({\n  environment: "sandbox",\n  baseUrl: ' + JSON.stringify(location.origin) + ',\n  apiKey: process.env.MANDATE_API_KEY\n});\nconst policy = await mandate.policies.create({\n  maxSlippageBps: 30, perTradeCap: { WBNB: "1" }\n});\nconsole.log(await mandate.policies.evaluate({\n  policyId: policy.id,\n  intent: { action: "swap", tokenIn: "WBNB", tokenOut: "USDT", amount: "2", slippageBps: 30 }\n}));';
fetch('/v1/openapi.json', { signal: AbortSignal.timeout(10000), credentials: 'omit', cache: 'no-store' }).then(response => { if (!response.ok) throw new Error('API reference unavailable'); return response.json(); }).then(spec => {
  const rows = [];
  for (const [path, methods] of Object.entries(spec.paths)) for (const [method, operation] of Object.entries(methods)) {
    const row = document.createElement('tr');
    for (const text of [method.toUpperCase() + ' ' + path, operation.summary, operation.description || 'Public']) {
      const cell = document.createElement('td'); cell.textContent = text; row.append(cell);
    }
    rows.push(row);
  }
  document.getElementById('routes').replaceChildren(...rows);
  document.getElementById('referenceStatus').textContent = rows.length + ' implemented API operations.';
}).catch(() => { document.getElementById('referenceStatus').textContent = 'API reference unavailable. Retry later or inspect /v1/openapi.json.'; });
