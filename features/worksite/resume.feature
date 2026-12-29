Feature: Recover the worksite of an interrupted turn
  A turn may have unfinished files in its directory. Keep that directory
  for the turn while it waits to resume. Once it finishes or is dropped,
  the next turn can use the directory.

  Background:
    Given an Isaac root at "isaac-state"
    And default Grover setup
    And config file "isaac.edn" containing:
      """
      {:resource-pools {"decks" {:type :worksite
                                 :members ["/ships/cordelia/chart-room" "/ships/cordelia/galley"]}}}
      """
    And the isaac EDN file "config/crew/keeper.edn" exists with:
      | path                    | value      |
      | model                   | grover     |
      | tools.allow             | [:fs/read] |
      | tools.directories.allow | [:cwd]     |
    And the following sessions exist:
      | name   | crew   |
      | harbor | keeper |
      | jetty  | keeper |

  @wip
  Scenario: the resumed turn reads its own file even when the first member is free
    Given the file "/ships/cordelia/galley/log.txt" exists with:
      """
      Six sacks of flour.
      """
    And the following model responses are queued:
      | type      | content | model | wait | tool_call | arguments                |
      | text      | Aye     | echo  | true |           |                          |
      | tool_call |         | echo  |      | fs__read  | {"file_path": "log.txt"} |
      | text      | Counted | echo  |      |           |                          |
    When isaac is run with "worksites lock /ships/cordelia/chart-room"
    And the user sends "Check the log" on session "harbor" with resource pools "decks"
    Then within 5 seconds session "harbor" is waiting on the model
    When in-flight turns are suspended
    Then the turn result is "suspended"
    When isaac is run with "worksites unlock /ships/cordelia/chart-room"
    Then the exit code is 0
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    And the turn queue ticks at "2026-04-21T10:00:01Z"
    Then session "harbor" has transcript matching:
      | type    | message.role | message.content                  | cwd                    |
      | message | user         | Check the log                    | /ships/cordelia/galley |
      | message | toolResult   | #"(?s).*Six sacks of flour.*"    |                        |
      | message | assistant    | Counted                          |                        |
    When isaac is run with "worksites list"
    Then the stdout matches:
      | pattern                                |
      | decks\s+/ships/cordelia/galley\s+free  |

  @wip
  Scenario: another turn uses the next free member during a suspension
    Given the following model responses are queued:
      | type | content | model | wait |
      | text | Aye     | echo  | true |
      | text | Stowed  | echo  |      |
    When the user sends "Plot the course" on session "harbor" with resource pools "decks"
    Then within 5 seconds session "harbor" is waiting on the model
    When in-flight turns are suspended
    Then the turn result is "suspended"
    When isaac is run with "prompt -m 'Stow the flour' --session jetty --pool decks"
    Then session "jetty" has transcript matching:
      | type    | message.role | message.content | cwd                    |
      | message | user         | Stow the flour  | /ships/cordelia/galley |
      | message | assistant    | Stowed          |                        |
    When isaac is run with "worksites list"
    Then the stdout matches:
      | pattern                                                     |
      | decks\s+/ships/cordelia/chart-room\s+reserved \(harbor\)    |
      | decks\s+/ships/cordelia/galley\s+free                       |

  @wip
  Scenario: dropping a recovery held on another pool releases its worksite
    Given a scripted resource pool "crane" admits 1 turn at a time
    And the following model responses are queued:
      | type | content | model | wait |
      | text | Aye     | echo  | true |
      | text | Plotted | echo  |      |
    When the user sends "Lift the anchor" on session "harbor" with resource pools "decks, crane"
    Then within 5 seconds session "harbor" is waiting on the model
    When in-flight turns are suspended
    Then the turn result is "suspended"
    Given resource pool "crane" is closed
    And the isaac EDN file "turns/t-orig.edn" exists with:
      | path       | value                |
      | id         | t-orig               |
      | session    | harbor               |
      | input      | Lift the anchor      |
      | origin     | {:kind :cli}         |
      | state      | :running             |
      | created-at | 2026-04-21T09:59:00Z |
    When interrupted turns are resumed at "2026-04-21T10:00:00Z"
    And the turn queue ticks at "2026-04-21T10:00:01Z"
    And isaac is run with "turns list"
    Then the stdout matches:
      | session | state |
      | harbor  | held  |
    When isaac is run with "worksites list"
    Then the stdout matches:
      | pattern                                                  |
      | decks\s+/ships/cordelia/chart-room\s+reserved \(harbor\) |
    When isaac is run with "turns show t-orig"
    And isaac is run with "turns drop #held-id"
    Then the stdout contains "dropped"
    When isaac is run with "prompt -m 'Plot the course' --session jetty --pool decks"
    Then session "jetty" has transcript matching:
      | type    | message.role | message.content | cwd                        |
      | message | user         | Plot the course | /ships/cordelia/chart-room |
      | message | assistant    | Plotted         |                            |
