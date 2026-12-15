import { useState } from 'react'
import { problemMessage, type Account, type Currency } from '../api/client'
import { useDeposit, useOpenAccount } from '../api/hooks'
import { formatIban, formatMoney } from '../format'

export function AccountsCard({ accounts, canOpen }: { accounts: Account[]; canOpen: boolean }) {
  const openAccount = useOpenAccount()
  const [currency, setCurrency] = useState<Currency>('TRY')

  return (
    <section className="card" aria-labelledby="accounts-heading">
      <h2 id="accounts-heading">Accounts</h2>
      {accounts.length === 0 ? (
        <p>You have no accounts yet.</p>
      ) : (
        <table>
          <thead>
            <tr>
              <th scope="col">IBAN</th>
              <th scope="col">Currency</th>
              <th scope="col">Status</th>
              <th scope="col" className="number">
                Available
              </th>
            </tr>
          </thead>
          <tbody>
            {accounts.map((a) => (
              <tr key={a.accountId}>
                <td className="mono">{formatIban(a.iban)}</td>
                <td>{a.currency}</td>
                <td>{a.status}</td>
                <td className="number">{formatMoney(a.availableBalance.amount, a.availableBalance.currency)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      {accounts.map((account) => (
        <DepositForm account={account} key={account.accountId} />
      ))}

      {canOpen ? (
        <form
          onSubmit={(e) => {
            e.preventDefault()
            openAccount.mutate(currency)
          }}
        >
          <label htmlFor="currency">Currency</label>
          <select id="currency" value={currency} onChange={(e) => setCurrency(e.target.value as Currency)}>
            <option value="TRY">Turkish lira (TRY)</option>
            <option value="EUR">Euro (EUR)</option>
          </select>
          <button type="submit" disabled={openAccount.isPending}>
            {openAccount.isPending ? 'Opening…' : 'Open account'}
          </button>
          {openAccount.isError && (
            <p role="alert" className="error">
              {problemMessage(openAccount.error)}
            </p>
          )}
        </form>
      ) : (
        <p className="muted">Verify your identity to open an account.</p>
      )}
    </section>
  )
}

function DepositForm({ account }: { account: Account }) {
  const deposit = useDeposit(account)
  const [amount, setAmount] = useState('')

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault()
        deposit.mutate(amount)
      }}
    >
      <label htmlFor={`deposit-${account.accountId}`}>
        Add demo funds to {formatIban(account.iban)} ({account.currency})
      </label>
      <input
        id={`deposit-${account.accountId}`}
        inputMode="decimal"
        pattern="[0-9]{1,15}([.][0-9]{1,4})?"
        required
        value={amount}
        onChange={(event) => setAmount(event.target.value)}
      />
      <button type="submit" disabled={deposit.isPending || account.status !== 'ACTIVE'}>
        {deposit.isPending ? 'Adding funds…' : 'Add demo funds'}
      </button>
      {deposit.isError && (
        <p role="alert" className="error">
          {problemMessage(deposit.error)}
        </p>
      )}
    </form>
  )
}
