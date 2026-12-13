import { useState, type FormEvent } from 'react'
import { problemMessage, type Account, type Transfer, type TransferRequest } from '../api/client'
import { useCreateTransfer, useTransfers } from '../api/hooks'
import { formatIban, formatMoney } from '../format'

export function TransfersCard({ accounts }: { accounts: Account[] }) {
  const transfers = useTransfers(true)
  const createTransfer = useCreateTransfer()
  const activeAccounts = accounts.filter((account) => account.status === 'ACTIVE')
  const [sourceAccountId, setSourceAccountId] = useState(activeAccounts[0]?.accountId ?? '')
  const [destinationIban, setDestinationIban] = useState('')
  const [amount, setAmount] = useState('')
  const [reference, setReference] = useState('')
  const source = activeAccounts.find((account) => account.accountId === sourceAccountId)

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!source) return
    const body: TransferRequest = {
      sourceAccountId: source.accountId,
      destinationIban: destinationIban.replaceAll(' ', '').toUpperCase(),
      amount: { amount, currency: source.currency },
      ...(reference.trim() ? { reference: reference.trim() } : {}),
    }
    createTransfer.mutate(body)
  }

  return (
    <section className="card" aria-labelledby="transfers-heading">
      <h2 id="transfers-heading">Transfers</h2>
      {activeAccounts.length > 0 ? (
        <form onSubmit={submit}>
          <label htmlFor="transfer-source">From account</label>
          <select
            id="transfer-source"
            value={sourceAccountId}
            onChange={(event) => setSourceAccountId(event.target.value)}
          >
            {activeAccounts.map((account) => (
              <option value={account.accountId} key={account.accountId}>
                {formatIban(account.iban)} · {account.currency} ·{' '}
                {formatMoney(account.availableBalance.amount, account.currency)} available
              </option>
            ))}
          </select>
          <label htmlFor="transfer-destination">Destination IBAN</label>
          <input
            id="transfer-destination"
            autoComplete="off"
            required
            minLength={15}
            maxLength={34}
            value={destinationIban}
            onChange={(event) => setDestinationIban(event.target.value)}
          />
          <label htmlFor="transfer-amount">Amount ({source?.currency ?? ''})</label>
          <input
            id="transfer-amount"
            inputMode="decimal"
            min="0.0001"
            step="0.0001"
            type="number"
            required
            value={amount}
            onChange={(event) => setAmount(event.target.value)}
          />
          <label htmlFor="transfer-reference">Reference (optional)</label>
          <input
            id="transfer-reference"
            maxLength={140}
            value={reference}
            onChange={(event) => setReference(event.target.value)}
          />
          <button type="submit" disabled={createTransfer.isPending || !source}>
            {createTransfer.isPending ? 'Sending…' : 'Send transfer'}
          </button>
          {createTransfer.isError && (
            <p role="alert" className="error">
              {problemMessage(createTransfer.error)}
            </p>
          )}
          {createTransfer.data && (
            <p role="status">
              Transfer {createTransfer.data.transferId} is {createTransfer.data.state}.
            </p>
          )}
        </form>
      ) : (
        <p className="muted">Open an active account before sending a transfer.</p>
      )}

      <h3>Recent transfers</h3>
      {transfers.isPending && <p role="status">Loading transfers…</p>}
      {transfers.isError && (
        <p role="alert" className="error">
          {problemMessage(transfers.error)}
        </p>
      )}
      {transfers.data?.length === 0 && <p>You have no transfers yet.</p>}
      {transfers.data && transfers.data.length > 0 && (
        <table>
          <thead>
            <tr>
              <th scope="col">Destination</th>
              <th scope="col" className="number">
                Amount
              </th>
              <th scope="col">Status</th>
              <th scope="col">Created</th>
            </tr>
          </thead>
          <tbody>
            {transfers.data.map((transfer) => (
              <TransferRow transfer={transfer} key={transfer.transferId} />
            ))}
          </tbody>
        </table>
      )}
    </section>
  )
}

function TransferRow({ transfer }: { transfer: Transfer }) {
  return (
    <tr>
      <td className="mono">{formatIban(transfer.destinationIban)}</td>
      <td className="number">{formatMoney(transfer.amount.amount, transfer.amount.currency)}</td>
      <td data-state={transfer.state}>{transfer.state}</td>
      <td>{new Date(transfer.createdAt).toLocaleString()}</td>
    </tr>
  )
}
