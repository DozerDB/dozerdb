/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { render, screen } from '@testing-library/react'
import React from 'react'

import ErrorBoundary from './ErrorBoundary'

const Broken = (): JSX.Element => {
  throw new Error('broken on purpose')
}

describe('ErrorBoundary', () => {
  test('shows its children while they render', () => {
    render(<ErrorBoundary>all good</ErrorBoundary>)
    expect(screen.getByText('all good')).toBeTruthy()
  })

  test('shows the error and a reload button when a child fails', () => {
    const log = jest.spyOn(console, 'error').mockImplementation(() => undefined)
    render(
      <ErrorBoundary caption="Try again">
        <Broken />
      </ErrorBoundary>
    )
    expect(screen.getByText(/broken on purpose/)).toBeTruthy()
    expect(screen.getByRole('button', { name: 'Try again' })).toBeTruthy()
    log.mockRestore()
  })
})
