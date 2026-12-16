import { useState } from 'react'
import { problemMessage, type Account, type Statement } from '../api/client'
import { useHistory, useStatement } from '../api/hooks'
import { currentMonth, describeTransaction, recentMonths } from '../activity'
import { formatIban, formatMoney } from '../format'

const day = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' })
const monthName = new Intl.DateTimeFormat(undefined, { month: 'long', year: 'numeric', timeZone: 'UTC' })

/**
 * History and a monthly statement for one account. Both come from the read side (CQRS), which
 * follows the ledger through Kafka, so a new transaction can take a few seconds to appear.
 */
export function ActivityCard({ accounts }: { accounts: Account[] }) {
  const [accountId, setAccountId] = useState(accounts[0]?.accountId ?? '')
  const account = accounts.find((item) => item.accountId === accountId) ?? accounts[0]

  return (
    <section className="card" aria-labelledby="activity-heading">
      <h2 id="activity-heading">Activity</h2>
      <label htmlFor="activity-account">Show activity for</label>
      <select id="activity-account" value={account?.accountId ?? ''} onChange={(event) => setAccountId(event.target.value)}>
        {accounts.map((item) => (
          <option value={item.accountId} key={item.accountId}>
            {formatIban(item.iban)} · {item.currency}
          </option>
        ))}
      </select>
      {account && <MonthSummary account={account} />}
      {account && <History account={account} />}
    </section>
  )
}

function MonthSummary({ account }: { account: Account }) {
  const [months] = useState(() => recentMonths())
  const [month, setMonth] = useState(() => currentMonth())
  const statement = useStatement(account.accountId, month)
  return (
    <>
      <label htmlFor="statement-month">Statement month</label>
      <select id="statement-month" value={month} onChange={(event) => setMonth(event.target.value)}>
        {months.map((item) => (
          <option value={item} key={item}>
            {monthName.format(new Date(`${item}-01T00:00:00Z`))}
          </option>
        ))}
      </select>
      {statement.isPending && <p className="muted">Loading the statement…</p>}
      {statement.isError && (
        <p role="alert" className="error">
          {problemMessage(statement.error)}
        </p>
      )}
      {statement.data && <StatementFigures statement={statement.data} />}
    </>
  )
}

function StatementFigures({ statement }: { statement: Statement }) {
  const money = (value: { amount: string; currency: string }) => formatMoney(value.amount, value.currency)
  return (
    <dl className="figures" aria-label="Month figures">
      <div>
        <dt>Opening balance</dt>
        <dd>{money(statement.openingBalance)}</dd>
      </div>
      <div>
        <dt>Money in</dt>
        <dd>{money(statement.totalIn)}</dd>
      </div>
      <div>
        <dt>Money out</dt>
        <dd>{money(statement.totalOut)}</dd>
      </div>
      <div>
        <dt>Closing balance</dt>
        <dd>{money(statement.closingBalance)}</dd>
      </div>
    </dl>
  )
}

function History({ account }: { account: Account }) {
  const history = useHistory(account.accountId)
  const items = history.data?.pages.flatMap((page) => page.items) ?? []
  return (
    <>
      <h3>History</h3>
      {history.isPending && <p className="muted">Loading history…</p>}
      {history.isError && (
        <p role="alert" className="error">
          {problemMessage(history.error)}
        </p>
      )}
      {history.isSuccess && items.length === 0 && <p>No booked transactions yet. They appear here a few seconds after booking.</p>}
      {items.length > 0 && (
        <ul className="history" aria-label="Account history">
          {items.map((item) => (
            <li key={item.transactionId}>
              <span>{describeTransaction(item)}</span>
              <span className={`number ${item.direction === 'IN' ? 'in' : 'out'}`}>
                {item.direction === 'IN' ? '+' : '−'}
                {formatMoney(item.amount.amount, item.amount.currency)}
              </span>
              <time dateTime={item.bookedAt}>{day.format(new Date(item.bookedAt))}</time>
              {item.balanceAfter && (
                <span className="muted">Balance {formatMoney(item.balanceAfter.amount, item.balanceAfter.currency)}</span>
              )}
            </li>
          ))}
        </ul>
      )}
      {history.hasNextPage && (
        <button type="button" className="secondary" onClick={() => void history.fetchNextPage()} disabled={history.isFetchingNextPage}>
          {history.isFetchingNextPage ? 'Loading…' : 'Show older'}
        </button>
      )}
    </>
  )
}
