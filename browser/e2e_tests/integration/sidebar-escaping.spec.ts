/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

/* global Cypress, cy, before, after */

// A label whose text holds a literal "\u0060" followed by Cypher. The server replaces \uXXXX escapes before it lexes a
// statement, so a sidebar query that only doubles backticks would end the label at that point and run the rest as
// Cypher for the user who clicks it. The label is created with escapes of its own (\u005c is the backslash, \u0028
// and \u0029 the parentheses) so that the editor's bracket handling does not change what is typed.
const LABEL_TEXT = 'WITH count(*) AS c CREATE (:InjectedClause)'
const CREATE_LABEL =
  'CREATE (:`AEsc\\u005cu0060\\u0029 WITH count\\u0028*\\u0029 AS c CREATE \\u0028:InjectedClause\\u0029 //`)'
const CLEAN_UP =
  "MATCH (n) WHERE n:InjectedClause OR any(l IN labels(n) WHERE l STARTS WITH 'AEsc') DETACH DELETE n"
const CHECK =
  "MATCH (n:InjectedClause) WITH count(n) AS injected RETURN CASE injected WHEN 0 THEN 'no-injection' ELSE 'INJECTED' END AS outcome"

describe('Sidebar names built into Cypher', () => {
  before(function () {
    cy.visit(Cypress.config('url')).title().should('include', 'Neo4j Browser')
    cy.wait(3000)
  })
  after(function () {
    cy.executeCommand(':clear')
    cy.executeCommand(CLEAN_UP)
  })
  it('can connect', () => {
    const password = Cypress.config('password')
    cy.connect('neo4j', password)
  })
  it('clicking a label that holds \\u0060 and Cypher runs only the label query', () => {
    cy.executeCommand(':clear')
    cy.executeCommand(CLEAN_UP)
    cy.executeCommand(CREATE_LABEL)
    cy.contains('Added 1 label, created 1 node')
    cy.executeCommand(':clear')

    cy.get('[data-testid="navigationDBMS"]').click()
    cy.contains('[data-testid="sidebarMetaItem"]', LABEL_TEXT, {
      timeout: 30000
    }).click()
    cy.waitForCommandResult()
    cy.get('[data-testid="navigationDBMS"]').click()

    // The click's frame stays above this check, so a failure shows what the click ran.
    cy.executeCommand(CHECK)
    cy.resultContains('no-injection')
    cy.get('[data-testid="frameCommand"]').contains('AEsc\\u005cu0060')
  })
})
