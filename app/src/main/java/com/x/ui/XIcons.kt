package com.x.ui

import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AddCircle
import top.yukonga.miuix.kmp.icon.symbol.Ai
import top.yukonga.miuix.kmp.icon.symbol.Audio
import top.yukonga.miuix.kmp.icon.symbol.AuthenticityCheck
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Background
import top.yukonga.miuix.kmp.icon.symbol.Backup
import top.yukonga.miuix.kmp.icon.symbol.BackupData
import top.yukonga.miuix.kmp.icon.symbol.BottomSplitScreen1
import top.yukonga.miuix.kmp.icon.symbol.Calculator
import top.yukonga.miuix.kmp.icon.symbol.Clear
import top.yukonga.miuix.kmp.icon.symbol.CollapseList
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Currency
import top.yukonga.miuix.kmp.icon.symbol.CurrencyConversion
import top.yukonga.miuix.kmp.icon.symbol.Data
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.DigitalStatistics
import top.yukonga.miuix.kmp.icon.symbol.DisplayBrightness
import top.yukonga.miuix.kmp.icon.symbol.Document
import top.yukonga.miuix.kmp.icon.symbol.Download
import top.yukonga.miuix.kmp.icon.symbol.Edit
import top.yukonga.miuix.kmp.icon.symbol.Error1
import top.yukonga.miuix.kmp.icon.symbol.ExpandList
import top.yukonga.miuix.kmp.icon.symbol.Extract
import top.yukonga.miuix.kmp.icon.symbol.Favorites
import top.yukonga.miuix.kmp.icon.symbol.Financial
import top.yukonga.miuix.kmp.icon.symbol.Forward
import top.yukonga.miuix.kmp.icon.symbol.GameConsole
import top.yukonga.miuix.kmp.icon.symbol.Gift
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.Hide
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.HorizontalSplit
import top.yukonga.miuix.kmp.icon.symbol.IdCard
import top.yukonga.miuix.kmp.icon.symbol.Image
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Keyboard
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.ListView
import top.yukonga.miuix.kmp.icon.symbol.Location
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.Log1
import top.yukonga.miuix.kmp.icon.symbol.Messages
import top.yukonga.miuix.kmp.icon.symbol.Moments
import top.yukonga.miuix.kmp.icon.symbol.MyDevice
import top.yukonga.miuix.kmp.icon.symbol.Next
import top.yukonga.miuix.kmp.icon.symbol.Notes
import top.yukonga.miuix.kmp.icon.symbol.Notifications
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.OpenWithOtherApp
import top.yukonga.miuix.kmp.icon.symbol.PadDevice
import top.yukonga.miuix.kmp.icon.symbol.Phone
import top.yukonga.miuix.kmp.icon.symbol.Prohibit
import top.yukonga.miuix.kmp.icon.symbol.Profile
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.RemoveContact
import top.yukonga.miuix.kmp.icon.symbol.Replace
import top.yukonga.miuix.kmp.icon.symbol.Save
import top.yukonga.miuix.kmp.icon.symbol.Scan
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Security2
import top.yukonga.miuix.kmp.icon.symbol.SecurityStatus
import top.yukonga.miuix.kmp.icon.symbol.Send
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.SharedMembers
import top.yukonga.miuix.kmp.icon.symbol.Show
import top.yukonga.miuix.kmp.icon.symbol.Sleep
import top.yukonga.miuix.kmp.icon.symbol.Smile
import top.yukonga.miuix.kmp.icon.symbol.Steps
import top.yukonga.miuix.kmp.icon.symbol.Stopwatch
import top.yukonga.miuix.kmp.icon.symbol.SuperXiaoai
import top.yukonga.miuix.kmp.icon.symbol.SystemUpdate
import top.yukonga.miuix.kmp.icon.symbol.Tags
import top.yukonga.miuix.kmp.icon.symbol.Tasks
import top.yukonga.miuix.kmp.icon.symbol.Theme
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.icon.symbol.Undo
import top.yukonga.miuix.kmp.icon.symbol.VerticalSplit
import top.yukonga.miuix.kmp.icon.symbol.Video
import top.yukonga.miuix.kmp.icon.symbol.Waiting
import top.yukonga.miuix.kmp.icon.symbol.Wallet
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector

/** 功能与设置项的语义图标。 */
internal object XIcons {
    val AddCircle by lazy { MiuixIcons.Symbol.AddCircle.toImageVector() }
    val Ai by lazy { MiuixIcons.Symbol.Ai.toImageVector() }
    val Assistant by lazy { MiuixIcons.Symbol.SuperXiaoai.toImageVector() }
    val Xposed by lazy { xposedIcon() }
    val ArrowRight by lazy { MiuixIcons.Symbol.Next.toImageVector(weight = SymbolWeights.Light) }
    val Audio by lazy { MiuixIcons.Symbol.Audio.toImageVector() }
    val AuthenticityCheck by lazy { MiuixIcons.Symbol.AuthenticityCheck.toImageVector() }
    val Back by lazy { MiuixIcons.Symbol.Back.toImageVector(weight = SymbolWeights.Light) }
    val Backup by lazy { MiuixIcons.Symbol.BackupData.toImageVector() }
    val Cache by lazy { MiuixIcons.Symbol.Backup.toImageVector() }
    val Calculator by lazy { MiuixIcons.Symbol.Calculator.toImageVector() }
    val Copy by lazy { MiuixIcons.Symbol.Copy.toImageVector() }
    val Delete by lazy { MiuixIcons.Symbol.Delete.toImageVector() }
    val Diagnostics by lazy { MiuixIcons.Symbol.Log1.toImageVector() }
    val Document by lazy { MiuixIcons.Symbol.Document.toImageVector() }
    val Download by lazy { MiuixIcons.Symbol.Download.toImageVector() }
    val Edit by lazy { MiuixIcons.Symbol.Edit.toImageVector() }
    val Emoji by lazy { MiuixIcons.Symbol.Smile.toImageVector() }
    val Forward by lazy { MiuixIcons.Symbol.Forward.toImageVector() }
    val GridView by lazy { MiuixIcons.Symbol.GridView.toImageVector() }
    val Hide by lazy { MiuixIcons.Symbol.Hide.toImageVector() }
    val Home by lazy { MiuixIcons.Symbol.HomeScreen.toImageVector() }
    val IdCard by lazy { MiuixIcons.Symbol.IdCard.toImageVector() }
    val Image by lazy { MiuixIcons.Symbol.Image.toImageVector() }
    val Import by lazy { MiuixIcons.Symbol.Import.toImageVector() }
    val Info by lazy { MiuixIcons.Symbol.Info.toImageVector() }
    val Link by lazy { MiuixIcons.Symbol.Link.toImageVector() }
    val ListView by lazy { MiuixIcons.Symbol.ListView.toImageVector() }
    val Location by lazy { MiuixIcons.Symbol.Location.toImageVector() }
    val Lock by lazy { MiuixIcons.Symbol.Lock.toImageVector() }
    val Members by lazy { MiuixIcons.Symbol.SharedMembers.toImageVector() }
    val Messages by lazy { MiuixIcons.Symbol.Messages.toImageVector() }
    val Moments by lazy { MiuixIcons.Symbol.Moments.toImageVector() }
    val Notifications by lazy { MiuixIcons.Symbol.Notifications.toImageVector() }
    val Notes by lazy { MiuixIcons.Symbol.Notes.toImageVector() }
    val Ok by lazy { MiuixIcons.Symbol.Ok.toImageVector() }
    val Phone by lazy { MiuixIcons.Symbol.Phone.toImageVector() }
    val Profile by lazy { MiuixIcons.Symbol.Profile.toImageVector() }
    val Refresh by lazy { MiuixIcons.Symbol.Refresh.toImageVector() }
    val RemoveContact by lazy { MiuixIcons.Symbol.RemoveContact.toImageVector() }
    val Save by lazy { MiuixIcons.Symbol.Save.toImageVector() }
    val Scan by lazy { MiuixIcons.Symbol.Scan.toImageVector() }
    val Search by lazy { MiuixIcons.Symbol.Search.toImageVector() }
    val Send by lazy { MiuixIcons.Symbol.Send.toImageVector() }
    val Settings by lazy { MiuixIcons.Symbol.Settings.toImageVector() }
    val Share by lazy { MiuixIcons.Symbol.Share.toImageVector() }
    val Shield by lazy { MiuixIcons.Symbol.Security2.toImageVector() }
    val Show by lazy { MiuixIcons.Symbol.Show.toImageVector() }
    val Smartphone by lazy { MiuixIcons.Symbol.MyDevice.toImageVector() }
    val Source by lazy { MiuixIcons.Symbol.OpenWithOtherApp.toImageVector() }
    val Statistics by lazy { MiuixIcons.Symbol.DigitalStatistics.toImageVector() }
    val Steps by lazy { MiuixIcons.Symbol.Steps.toImageVector() }
    val Stopwatch by lazy { MiuixIcons.Symbol.Stopwatch.toImageVector() }
    val Tablet by lazy { MiuixIcons.Symbol.PadDevice.toImageVector() }
    val Tag by lazy { MiuixIcons.Symbol.Tags.toImageVector() }
    val Tasks by lazy { MiuixIcons.Symbol.Tasks.toImageVector() }
    val Theme by lazy { MiuixIcons.Symbol.Theme.toImageVector() }
    val Tune by lazy { MiuixIcons.Symbol.Tune.toImageVector() }
    val Video by lazy { MiuixIcons.Symbol.Video.toImageVector() }
    val Undo by lazy { MiuixIcons.Symbol.Undo.toImageVector() }

    val Blur by lazy { MiuixIcons.Symbol.Background.toImageVector() }
    val ExpandLess by lazy { MiuixIcons.Symbol.CollapseList.toImageVector() }
    val ExpandMore by lazy { MiuixIcons.Symbol.ExpandList.toImageVector() }
    val FloatingBar by lazy { MiuixIcons.Symbol.BottomSplitScreen1.toImageVector() }
    val Restart by lazy { MiuixIcons.Symbol.Refresh.toImageVector() }
    val TypingOff by lazy { MiuixIcons.Symbol.Keyboard.toImageVector() }
    val UpdateOff by lazy { MiuixIcons.Symbol.SystemUpdate.toImageVector() }
    val RockPaperScissors by lazy { MiuixIcons.Symbol.Smile.toImageVector() }
    val Repeat by lazy { MiuixIcons.Symbol.Replace.toImageVector() }
    val Heart by lazy { MiuixIcons.Symbol.Favorites.toImageVector() }
    val Dice by lazy { MiuixIcons.Symbol.GameConsole.toImageVector() }
    val Wallet by lazy { MiuixIcons.Symbol.Wallet.toImageVector() }
    val Currency by lazy { MiuixIcons.Symbol.Currency.toImageVector() }
    val CurrencyConversion by lazy { MiuixIcons.Symbol.CurrencyConversion.toImageVector() }
    val Financial by lazy { MiuixIcons.Symbol.Financial.toImageVector() }
    val RedPacket by lazy { MiuixIcons.Symbol.Gift.toImageVector() }
    val AdsOff by lazy { MiuixIcons.Symbol.Prohibit.toImageVector() }
    val Clear by lazy { MiuixIcons.Symbol.Clear.toImageVector() }
    val DeviceCheck by lazy { MiuixIcons.Symbol.SecurityStatus.toImageVector() }
    val TextSize by lazy { MiuixIcons.Symbol.Extract.toImageVector() }
    val Sun by lazy { MiuixIcons.Symbol.DisplayBrightness.toImageVector() }
    val Moon by lazy { MiuixIcons.Symbol.Sleep.toImageVector() }
    val HorizontalSpacing by lazy { MiuixIcons.Symbol.HorizontalSplit.toImageVector() }
    val VerticalSpacing by lazy { MiuixIcons.Symbol.VerticalSplit.toImageVector() }
    val Warning by lazy { MiuixIcons.Symbol.Error1.toImageVector() }
    val Database by lazy { MiuixIcons.Symbol.Data.toImageVector() }
    val Clock by lazy { MiuixIcons.Symbol.Waiting.toImageVector() }
}
