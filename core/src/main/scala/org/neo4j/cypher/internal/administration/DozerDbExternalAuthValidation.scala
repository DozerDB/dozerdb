/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.neo4j.cypher.internal.administration

import org.neo4j.configuration.Config
import org.neo4j.configuration.DozerDbSettings
import org.neo4j.cypher.internal.ast.ExternalAuth
import org.neo4j.cypher.internal.ast.NativeAuth
import org.neo4j.cypher.internal.notification.AuthProviderNotDefined
import org.neo4j.cypher.internal.notification.ExternalAuthNotEnabled
import org.neo4j.cypher.internal.notification.InternalNotification
import org.neo4j.cypher.internal.procs.Continue
import org.neo4j.cypher.internal.procs.NotifyAndContinue
import org.neo4j.cypher.internal.procs.QueryHandlerResult

import scala.jdk.CollectionConverters.ListHasAsScala

/**
 * User auth provider links follow the documented contract: a link to a provider that is not configured for
 * authentication, or any external link while local users are not required, is stored with a notification
 * because it has no effect until the configuration enables it.
 */
object DozerDbExternalAuthValidation {

  def apply(config: Config): (Seq[ExternalAuth], Option[NativeAuth]) => QueryHandlerResult =
    (externalAuths, _) => {
      val configured = config.get(DozerDbSettings.authentication_providers).asScala.toSet
      val notifications: Set[InternalNotification] =
        externalAuths.map(_.provider).filterNot(configured.contains).map(AuthProviderNotDefined(_)).toSet ++
          (if (externalAuths.nonEmpty && !config.get(DozerDbSettings.require_local_user).booleanValue())
             Set(ExternalAuthNotEnabled())
           else Set.empty)
      if (notifications.isEmpty) Continue else NotifyAndContinue(notifications)
    }
}
