import { useState } from 'react'
import { problemMessage, type Customer } from '../api/client'
import { useSubmitKyc } from '../api/hooks'
import { kycLabel } from '../format'

export function ProfileCard({ customer }: { customer: Customer }) {
  const submitKyc = useSubmitKyc()
  const [documentType, setDocumentType] = useState<'NATIONAL_ID' | 'PASSPORT'>('NATIONAL_ID')

  return (
    <section className="card" aria-labelledby="profile-heading">
      <h2 id="profile-heading">Identity verification</h2>
      <p>
        Status:{' '}
        <strong data-testid="kyc-status" data-state={customer.kycStatus}>
          {kycLabel(customer.kycStatus)}
        </strong>
      </p>

      {customer.kycStatus === 'AWAITING_DOCUMENTS' && (
        <form
          onSubmit={(e) => {
            e.preventDefault()
            submitKyc.mutate(documentType)
          }}
        >
          <label htmlFor="document-type">Identity document</label>
          <select
            id="document-type"
            value={documentType}
            onChange={(e) => setDocumentType(e.target.value as 'NATIONAL_ID' | 'PASSPORT')}
          >
            <option value="NATIONAL_ID">National ID card</option>
            <option value="PASSPORT">Passport</option>
          </select>
          <button type="submit" disabled={submitKyc.isPending}>
            {submitKyc.isPending ? 'Verifying…' : 'Verify my identity'}
          </button>
          {submitKyc.isError && (
            <p role="alert" className="error">
              {problemMessage(submitKyc.error)}
            </p>
          )}
        </form>
      )}
      {customer.kycStatus === 'IN_REVIEW' && <p>An analyst is reviewing your documents.</p>}
      {customer.kycStatus === 'REJECTED' && <p>We could not verify your identity. Please contact support.</p>}
    </section>
  )
}
